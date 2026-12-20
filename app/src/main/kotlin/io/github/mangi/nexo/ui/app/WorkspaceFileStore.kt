package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.terminal.RuntimeFileTransferLimits
import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import io.github.mangi.nexo.agent.device.AgentFileReferenceGateway
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceSearch
import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceSearchResult
import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceFolderArchive
import io.github.zhh_lgtm.nexo.workspace.files.FileToolBackend
import io.github.zhh_lgtm.nexo.workspace.files.FileToolKind
import io.github.zhh_lgtm.nexo.workspace.files.LocalFileToolBackend
import io.github.mangi.nexo.agent.terminal.ShellFileToolBackend
import io.github.mangi.nexo.agent.terminal.ShellProcessSupervisor
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.agent.terminal.runOneShotShell
import java.io.File
import java.io.IOException
import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceFileAccess
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal data class WorkspaceEntry(val path: String, val name: String, val directory: Boolean, val size: Long)

internal data class WorkspacePreview(
    val text: String,
    val sizeBytes: Long,
    val truncated: Boolean,
    val binary: Boolean,
)

internal class WorkspaceFileStore(
    context: Context,
    private val boundaryPath: String = "",
    private val backendFor: (File) -> FileToolBackend = ::workspaceBackend,
) {
    private val appContext = context.applicationContext
    private val artifactStore = io.github.mangi.nexo.data.repository.NexoArtifactLedger(appContext)
    private val root: File
        get() {
            val workspace = TerminalPrivateStorage.workspace(appContext.filesDir)
            if (!workspace.exists() && !workspace.mkdirs()) {
                throw IOException("WORKSPACE_DIRECTORY_UNAVAILABLE")
            }
            if (!workspace.isDirectory) throw IOException("WORKSPACE_DIRECTORY_UNAVAILABLE")
            return workspace.canonicalFile
        }

    private val boundary: File
        get() {
            val workspace = root
            return WorkspaceFileAccess.boundary(workspace, boundaryPath)
        }

    suspend fun list(path: String): List<WorkspaceEntry> = withContext(Dispatchers.IO) {
        val backend = backendFor(root)
        val directory = resolve(backend, path)
        val entries = mutableListOf<WorkspaceEntry>()
        var offset = 0
        var revision: String? = null
        do {
            ensureActive()
            val page = backend.list(directory, offset, 200, revision)
            revision = page.revision
            page.entries.forEach { entry ->
                val target = if (entry.kind == FileToolKind.SYMLINK) backend.stat(backend.resolve(entry.path)) else entry
                if (File(target.path).canonicalFile.toPath().startsWith(boundary.toPath()) && target.kind in setOf(FileToolKind.FILE, FileToolKind.DIRECTORY)) {
                    entries += WorkspaceEntry(File(entry.path).relativeTo(root).invariantSeparatorsPath, entry.name,
                        target.kind == FileToolKind.DIRECTORY, target.sizeBytes)
                }
            }
            if (!page.hasMore) break
            check(page.nextOffset > offset) { "WORKSPACE_INVALID_PAGE" }
            offset = page.nextOffset
        } while (true)
        entries.sortedWith(compareByDescending<WorkspaceEntry> { it.directory }.thenBy { it.name.lowercase() })
    }

    suspend fun importFile(uri: Uri, subjectType: String? = null, subjectId: String? = null, projectId: String? = null): Boolean = withContext(Dispatchers.IO) {
        require(boundary == root) { "WORKSPACE_PATH_OUTSIDE_ROOT" }
        when (val result = AgentFileReferenceGateway.importDocumentUri(appContext, uri)) {
            is AgentFileReferenceGateway.Resolution.Success -> {
                val workspacePath = runCatching {
                    File(result.reference.absolutePath).canonicalFile.toPath()
                        .also { require(it.startsWith(root.toPath())) }
                        .let { root.toPath().relativize(it).toString().replace(File.separatorChar, '/') }
                }.getOrNull()
                workspacePath?.let {
                    artifactStore.record(io.github.zhh_lgtm.nexo.application.api.ArtifactRecord("artifact-${UUID.randomUUID()}",
                        "manual-import", it, result.reference.displayName, "file", io.github.zhh_lgtm.nexo.application.api.ArtifactStatus.VERIFIED,
                        System.currentTimeMillis(), System.currentTimeMillis(), projectId, subjectType, subjectId))
                }
                true
            }
            is AgentFileReferenceGateway.Resolution.Failure -> false
        }
    }

    suspend fun search(path: String, query: String, includeContents: Boolean): WorkspaceSearchResult {
        val caller = currentCoroutineContext()
        return runInterruptible(Dispatchers.IO) {
            val workspace = root
            val backend = backendFor(workspace)
            val directory = resolve(backend, path)
            WorkspaceSearch(workspace, backend).search(directory, query, includeContents) { caller.ensureActive() }
        }
    }

    suspend fun exportFile(path: String, destination: Uri) = withContext(Dispatchers.IO) {
        val backend = backendFor(root)
        val source = resolve(backend, path)
        val stat = backend.stat(source)
        check(stat.kind == FileToolKind.FILE) { "WORKSPACE_NOT_FILE" }
        val output = appContext.contentResolver.openOutputStream(destination, "wt")
            ?: throw java.io.IOException("EXPORT_UNAVAILABLE")
        output.use {
            val caller = currentCoroutineContext()
            WorkspaceFileAccess.copy(backend, source, stat, output) { caller.ensureActive() }
        }
    }

    suspend fun exportFolder(path: String, destination: Uri) {
        val caller = currentCoroutineContext()
        runInterruptible(Dispatchers.IO) {
            val workspace = root
            val backend = backendFor(workspace)
            val source = resolve(backend, path)
            val temporary = File.createTempFile("workspace-export-", ".zip", appContext.cacheDir)
            try {
                // Failures and cancellation during traversal leave the selected document untouched.
                temporary.outputStream().use { output ->
                    WorkspaceFolderArchive(workspace, backend).write(source, output) { caller.ensureActive() }
                }
                caller.ensureActive()
                val output = appContext.contentResolver.openOutputStream(destination, "wt")
                    ?: throw IOException("EXPORT_UNAVAILABLE")
                output.use {
                    temporary.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            caller.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                }
            } finally {
                temporary.delete()
            }
        }
    }

    suspend fun preview(path: String, maxBytes: Int = PREVIEW_LIMIT): WorkspacePreview = withContext(Dispatchers.IO) {
        require(maxBytes in 1..PREVIEW_LIMIT)
        val backend = backendFor(root)
        val source = resolve(backend, path)
        val stat = backend.stat(source)
        check(stat.kind == FileToolKind.FILE) { "WORKSPACE_NOT_FILE" }
        val caller = currentCoroutineContext()
        val preview = WorkspaceFileAccess.preview(backend, source, stat, maxBytes) { caller.ensureActive() }
        WorkspacePreview(preview.text, stat.sizeBytes, preview.truncated, preview.binary)
    }

    suspend fun createDirectory(parentPath: String, name: String) = withContext(Dispatchers.IO) {
        val backend = backendFor(root)
        val parent = resolve(backend, parentPath)
        requireDirectory(backend, parent)
        val safeName = validateName(name)
        backend.createDirectory(absoluteUnder(parent, safeName))
        Unit
    }

    suspend fun rename(path: String, newName: String) = withContext(Dispatchers.IO) {
        val backend = backendFor(root)
        val source = resolve(backend, path)
        requireNotRoot(source)
        val safeName = validateName(newName)
        val moved = backend.move(source, absoluteUnder(File(source).parent ?: root.path, safeName))
        artifactStore.workspaceChanged(File(source), File(moved.path))
        Unit
    }

    suspend fun copyInto(path: String, destinationDirectory: String) = withContext(Dispatchers.IO) {
        val backend = backendFor(root)
        val source = resolve(backend, path)
        requireNotRoot(source)
        val destination = resolve(backend, destinationDirectory)
        requireDirectory(backend, destination)
        backend.copy(source, absoluteUnder(destination, File(source).name))
        Unit
    }

    suspend fun moveInto(path: String, destinationDirectory: String) = withContext(Dispatchers.IO) {
        val backend = backendFor(root)
        val source = resolve(backend, path)
        requireNotRoot(source)
        val destination = resolve(backend, destinationDirectory)
        requireDirectory(backend, destination)
        val moved = backend.move(source, absoluteUnder(destination, File(source).name))
        artifactStore.workspaceChanged(File(source), File(moved.path))
        Unit
    }

    suspend fun delete(path: String): Unit = withContext(Dispatchers.IO) {
        val backend = backendFor(root)
        val source = resolve(backend, path)
        requireNotRoot(source)
        val stat = backend.stat(source)
        backend.delete(source, recursive = stat.kind == FileToolKind.DIRECTORY)
        artifactStore.workspaceChanged(File(source))
    }

    suspend fun prepareShare(path: String): Uri = withContext(Dispatchers.IO) {
        val backend = backendFor(root)
        val source = resolve(backend, path)
        val stat = backend.stat(source)
        check(stat.kind == FileToolKind.FILE) { "WORKSPACE_NOT_FILE" }
        val shareDirectory = File(appContext.cacheDir, "workspace-share").apply {
            if (!mkdirs() && !isDirectory) throw IOException("WORKSPACE_SHARE_UNAVAILABLE")
        }
        shareDirectory.listFiles()
            ?.sortedByDescending(File::lastModified)
            ?.drop(MAX_SHARE_CACHE_FILES - 1)
            ?.forEach { it.deleteRecursively() }
        val safeName = File(source).name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "file" }
        val target = File(shareDirectory, "${UUID.randomUUID()}-$safeName")
        val caller = currentCoroutineContext()
        try {
            target.outputStream().use { output ->
                WorkspaceFileAccess.copy(backend, source, stat, output) { caller.ensureActive() }
            }
            FileProvider.getUriForFile(appContext, "${appContext.packageName}.files", target)
        } catch (failure: Exception) {
            if (!target.delete() && target.exists()) failure.addSuppressed(IOException("WORKSPACE_SHARE_CLEANUP_FAILED"))
            throw failure
        }
    }

    suspend fun resolveLocalFile(path: String): File? = withContext(Dispatchers.IO) {
        runCatching {
            val backend = backendFor(root)
            val source = resolve(backend, path)
            val stat = backend.stat(source)
            if (stat.kind != FileToolKind.FILE) return@runCatching null
            File(source).takeIf { it.isFile && it.canRead() }
        }.getOrNull()
    }

    fun mimeType(path: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(File(path).extension.lowercase())
            ?: "application/octet-stream"

    private fun resolve(backend: FileToolBackend, path: String): String {
        return WorkspaceFileAccess.resolve(backend, boundary, path)
    }

    private fun validateName(name: String): String {
        return WorkspaceFileAccess.validateName(name)
    }

    private fun absoluteUnder(parent: String, name: String): String {
        val candidate = File(parent, name).canonicalFile
        require(candidate.toPath().startsWith(boundary.toPath())) { "WORKSPACE_PATH_OUTSIDE_ROOT" }
        return candidate.path
    }

    private fun requireDirectory(backend: FileToolBackend, path: String) {
        check(backend.stat(path).kind == FileToolKind.DIRECTORY) { "WORKSPACE_NOT_DIRECTORY" }
    }

    private fun requireNotRoot(path: String) {
        require(File(path).canonicalFile != boundary) { "WORKSPACE_ROOT_PROTECTED" }
    }

    private companion object {
        const val PREVIEW_LIMIT = 256 * 1024
        const val MAX_SHARE_CACHE_FILES = 12
    }
}

private fun workspaceBackend(root: File): FileToolBackend {
    if (!RootAccess.isGranted) return LocalFileToolBackend(RuntimeFileTransferLimits, root)
    val supervisor = ShellProcessSupervisor()
    return ShellFileToolBackend("android", "root", root.path, root.path) { command, input, limit ->
        runOneShotShell(supervisor, "root", command, timeoutSeconds = 20, stdin = input, maxOutputBytes = limit)
    }
}
