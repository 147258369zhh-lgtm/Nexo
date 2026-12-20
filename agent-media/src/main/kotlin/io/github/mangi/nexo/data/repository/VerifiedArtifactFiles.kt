package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

open class VerifiedArtifactFiles(context: Context) {
    protected val appContext = context.applicationContext
    protected val ledger = NexoArtifactLedger(appContext)

    fun readableUri(id: String): String? = runCatching {
        val record = ledger.find(id) ?: return null
        if (record.status != ArtifactStatus.VERIFIED) return null
        if (record.location == "content") record.path else localFile(record).toURI().toString()
    }.onFailure { if (it is java.util.concurrent.CancellationException) throw it }.getOrNull()

    private fun localFile(record: ArtifactRecord): File =
        requireLocalArtifact(record, WorkspaceLayout.workspace(appContext.filesDir))

    fun record(id: String): ArtifactRecord? = runCatching { ledger.find(id) }.onFailure { if (it is java.util.concurrent.CancellationException) throw it }.getOrNull()

    /** Reads only a verified text artifact, with a hard limit before allocating its body. */
    suspend fun readText(id: String, maxBytes: Int = 2 * 1024 * 1024): String = withContext(Dispatchers.IO) {
        require(maxBytes in 1..8 * 1024 * 1024)
        val record = ledger.find(id) ?: error("ARTIFACT_NOT_FOUND")
        check(record.status == ArtifactStatus.VERIFIED) { "ARTIFACT_NOT_VERIFIED" }
        val input = if (record.location == "content") appContext.contentResolver.openInputStream(Uri.parse(record.path))
            ?: error("ARTIFACT_NOT_READABLE") else localFile(record).inputStream()
        input.use { source ->
            val bytes = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = source.read(buffer)
                if (count < 0) break
                check(bytes.size().toLong() + count <= maxBytes) { "ARTIFACT_TEXT_TOO_LARGE" }
                bytes.write(buffer, 0, count)
            }
            val data = bytes.toByteArray()
            val mime = NexoArtifactMedia.detectedMimeType(record.mediaType, record.label, record.path, data.take(4096).toByteArray())
            check(mime.startsWith("text/") || mime == "application/xhtml+xml" || mime == "image/svg+xml" || mime == "application/json") { "ARTIFACT_NOT_TEXT" }
            data.toString(Charsets.UTF_8).removePrefix("\uFEFF")
        }
    }

    /** Relative assets of a verified local HTML document, never an arbitrary private-file gateway. */
    fun localResource(id: String, relativePath: String): File? = runCatching {
        val record = ledger.find(id) ?: return null
        if (record.status != ArtifactStatus.VERIFIED || record.location == "content") return null
        val source = localFile(record)
        val mime = source.inputStream().use { NexoArtifactMedia.detectedMimeType(record.mediaType, record.label, record.path, it.readNBytes(4096)) }
        if (NexoArtifactMedia.kind(mime, record.label, record.path) != NexoArtifactMedia.Kind.HTML) return null
        val relative = relativePath.substringBefore('?').substringBefore('#')
        if (relative.isBlank() || relative.startsWith('/') || relative.startsWith('\\') ||
            ':' in relative || '\u0000' in relative || '\\' in relative) return null
        val root = source.parentFile?.canonicalFile ?: return null
        val candidate = File(root, relative).canonicalFile
        if (!candidate.toPath().startsWith(root.toPath())) return null
        // A document in the workspace root must not become a gateway to unrelated files.
        val allowed = ledger.list(10_000).filter { other ->
            other.status == ArtifactStatus.VERIFIED && other.runId == record.runId && other.location != "content" &&
                (other.subjectType == record.subjectType && other.subjectId == record.subjectId)
        }.mapNotNull { other -> runCatching { other to localFile(other) }.onFailure { if (it is java.util.concurrent.CancellationException) throw it }.getOrNull() }
        allowed.firstOrNull { it.second == candidate }?.second ?: allowed.filter { (other, file) ->
            // Transport attachments have collision-safe physical names; their original labels
            // remain the names used by sibling HTML/CSS documents.
            file.parentFile == root && other.label == relative.substringAfterLast('/')
        }.singleOrNull()?.second
    }.onFailure { if (it is java.util.concurrent.CancellationException) throw it }.getOrNull()

    /** Copies the verified artifact into the caller-selected SAF destination. */
    suspend fun exportTo(id: String, destination: Uri) = withContext(Dispatchers.IO) {
        val record = ledger.find(id) ?: error("ARTIFACT_NOT_FOUND")
        check(record.status == ArtifactStatus.VERIFIED) { "ARTIFACT_NOT_VERIFIED" }
        val resolver = appContext.contentResolver
        val input = if (record.location == "content") {
            val uri = Uri.parse(record.path)
            check(!sameDocument(uri, destination)) { "ARTIFACT_EXPORT_SAME_DOCUMENT" }
            resolver.openInputStream(uri) ?: throw java.io.IOException("ARTIFACT_NOT_READABLE")
        } else {
            localFile(record).inputStream()
        }
        io.github.mangi.nexo.core.StoragePressure.beforeWrite(appContext.filesDir, record.sizeBytes)
        // The caller owns the destination. Never delete it on an I/O error or cancellation.
        input.use { source ->
            val buffer = ByteArray(64 * 1024)
            currentCoroutineContext().ensureActive()
            var count = source.read(buffer)
            currentCoroutineContext().ensureActive()
            val output = resolver.openOutputStream(destination, "wt")
                ?: throw java.io.IOException("ARTIFACT_EXPORT_UNAVAILABLE")
            output.use { sink ->
                while (count >= 0) {
                    currentCoroutineContext().ensureActive()
                    sink.write(buffer, 0, count)
                    count = source.read(buffer)
                }
                sink.flush()
            }
        }
        ledger.markExported(id)
        Unit
    }

    private fun sameDocument(source: Uri, destination: Uri): Boolean {
        if (source == destination) return true
        if (source.authority != destination.authority || source.scheme != destination.scheme) return false
        // A tree URI and a document URI can name the same SAF document.
        fun documentId(uri: Uri): String? {
            val segments = uri.pathSegments
            return if (segments.size >= 2 && segments[segments.size - 2] == "document") segments.last() else null
        }
        val id = documentId(source) ?: return false
        return id == documentId(destination)
    }

    /** Uses a stable provider URI and media type for clipboard/image sharing. */
    suspend fun shareUri(id: String): Pair<Uri, String> = withContext(Dispatchers.IO) {
        val record = ledger.find(id) ?: error("ARTIFACT_NOT_FOUND")
        val type = NexoArtifactMedia.mimeType(record.mediaType, record.label, record.path)
        prepareShare(record) to type
    }

    suspend fun prepareShare(id: String): Uri = withContext(Dispatchers.IO) {
        prepareShare(ledger.find(id) ?: error("ARTIFACT_NOT_FOUND"))
    }

    protected suspend fun prepareShare(record: ArtifactRecord): Uri = withContext(Dispatchers.IO) {
        check(record.status == ArtifactStatus.VERIFIED) { "ARTIFACT_NOT_VERIFIED" }
        if (record.location == "content") return@withContext Uri.parse(record.path)
        val source = localFile(record)
        check(source.length() <= 256L * 1024L * 1024L) { "ARTIFACT_SHARE_TOO_LARGE" }
        val directory = File(appContext.cacheDir, "workspace-share").apply { check(isDirectory || mkdirs()) }
        val expiry = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
        directory.listFiles()?.filter { it.isFile && it.lastModified() < expiry }?.forEach { it.delete() }
        val name = source.name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").take(180).ifBlank { "file" }
        val destination = File(directory, "${UUID.randomUUID()}-$name")
        try {
            source.inputStream().use { input -> destination.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
            } }
            FileProvider.getUriForFile(appContext, "${appContext.packageName}.files", destination)
        } catch (failure: Throwable) { destination.delete(); throw failure }
    }
}

private fun requireLocalArtifact(record: ArtifactRecord, workspace: File): File {
    check(record.status == ArtifactStatus.VERIFIED) { "ARTIFACT_NOT_VERIFIED" }
    val file = when (record.location) {
        "workspace" -> {
            val root = workspace.canonicalFile
            File(root, record.path).canonicalFile.also { check(it.toPath().startsWith(root.toPath())) { "ARTIFACT_OUTSIDE_WORKSPACE" } }
        }
        "device" -> File(record.path).canonicalFile
        else -> error("ARTIFACT_NOT_LOCAL")
    }
    check(file.isFile && file.canRead()) { "ARTIFACT_NOT_READABLE" }
    return file
}

internal fun verifiedLocalArtifact(record: ArtifactRecord, workspace: File): File? = try {
    requireLocalArtifact(record, workspace)
} catch (cancelled: java.util.concurrent.CancellationException) {
    throw cancelled
} catch (_: IllegalStateException) {
    null
} catch (_: java.io.IOException) {
    null
} catch (_: SecurityException) {
    null
}
