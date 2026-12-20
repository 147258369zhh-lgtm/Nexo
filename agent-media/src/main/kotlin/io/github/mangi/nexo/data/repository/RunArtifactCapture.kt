package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference

import android.content.Context
import android.webkit.MimeTypeMap
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.mangi.nexo.data.repository.TerminalArtifactScan.scanTerminalFiles
import io.github.mangi.nexo.data.repository.TerminalArtifactScan.terminalDescriptors
import io.github.mangi.nexo.data.repository.TerminalArtifactScan.isAutoDeliverableTerminalFile
import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus
import java.io.File
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import org.json.JSONObject

/** Reads the native file backend's receipt, never paths claimed in assistant prose. */
object RunArtifactCapture {
    data class TerminalScanRoot(
        val environment: String,
        val directory: File,
        val deliveryBasePath: String? = null,
        val mirrorToWorkspace: Boolean = false,
        val deliverableExtensionsOnly: Boolean = false,
        val ownedByRun: String? = null,
    )

    class TerminalWorkspaceSnapshot internal constructor(
        internal val entries: Map<Path, String>,
        val incomplete: Boolean = false,
        internal val reports: List<JSONObject> = emptyList(),
    )
    /**
     * Adds a bounded, read-only receipt of files changed by one foreground terminal command.
     * This never registers or publishes an artifact; the Agent must still call deliver_file.
     */
    fun terminalResult(
        toolName: String,
        args: JSONObject,
        raw: String,
        startedAt: Long,
        roots: Collection<TerminalScanRoot>,
        snapshot: TerminalWorkspaceSnapshot? = null,
    ): String {
        val action = args.optString("action", "exec").lowercase()
        val shouldScan = when (toolName) {
            "terminal" -> action == "exec"
            "terminal_job" -> action in setOf("start", "read", "wait")
            "terminal_daemon" -> action in setOf("start", "logs")
            else -> false
        }
        if (!shouldScan) return raw
        val result = runCatching { JSONObject(raw) }.getOrNull()?.takeIf { it.optBoolean("ok") } ?: return raw
        val jobStartedAt = result.optLong("started_at", 0L).takeIf { it > 0L }
        val since = ((jobStartedAt ?: startedAt) - 1_500L).coerceAtLeast(0L)
        val scan = scanTerminalFiles(roots) { file, version, attrs ->
            if (snapshot != null) snapshot.entries[file] != version
            else attrs.lastModifiedTime().toMillis() >= since
        }
        val allFiles = terminalDescriptors(scan.files, roots)
        val files = allFiles.take(24)
        val incomplete = scan.incomplete || snapshot?.incomplete == true
        return result
            .put("generated_file_count", allFiles.size)
            .put("generated_files_truncated", allFiles.size > files.size)
            .put("generated_files_scan_incomplete", incomplete)
            .put("generated_files_scan_roots", org.json.JSONArray(scan.reports))
            .apply { if (snapshot?.incomplete == true) put("generated_files_initial_scan_roots", org.json.JSONArray(snapshot.reports)) }
            .put("generated_files_notice", "候选来自共享目录，可能包含其他会话文件；使用 list_directory 分页核对，交付须调用 deliver_file。扫描不完整时可能遗漏文件。")
            .put("artifact_registration", "requires_deliver_file")
            .put("generated_files", org.json.JSONArray().apply { files.forEach(::put) })
            .toString()
    }

    fun recentTerminalFiles(
        roots: Collection<TerminalScanRoot>,
        since: Long,
        limit: Int = 24,
    ): List<JSONObject> {
        if (limit <= 0) return emptyList()
        val found = scanTerminalFiles(roots) { _, _, attrs -> attrs.lastModifiedTime().toMillis() >= since }
        return terminalDescriptors(found.files, roots).take(limit)
    }

    fun snapshotTerminalRoots(roots: Collection<TerminalScanRoot>): TerminalWorkspaceSnapshot {
        val found = scanTerminalFiles(roots) { _, _, _ -> true }
        return TerminalWorkspaceSnapshot(found.files.mapValues { it.value.version }, found.incomplete, found.reports)
    }

    internal fun changedTerminalFiles(
        roots: Collection<TerminalScanRoot>,
        snapshot: TerminalWorkspaceSnapshot,
        limit: Int = 24,
    ): List<JSONObject> {
        val found = scanTerminalFiles(roots) { file, version, _ ->
            snapshot.entries[file] != version
        }
        return terminalDescriptors(found.files, roots).take(limit)
    }

    fun autoRegisterTerminalFiles(
        context: Context,
        call: AgentToolProtocol.ToolCall,
        wrappedRaw: String,
        roots: Collection<TerminalScanRoot>,
        subjectType: String?,
        subjectId: String?,
    ): String {
        if (subjectType.isNullOrBlank() || subjectId.isNullOrBlank() || call.name != "terminal") return wrappedRaw
        val owner = RunExecutionScope.current()?.executionIdentity ?: return wrappedRaw
        val payload = try { JSONObject(wrappedRaw) } catch (_: org.json.JSONException) { return wrappedRaw }
        registerTerminalLogs(context, call, payload, owner, subjectType, subjectId)
        if (!payload.optBoolean("ok") || payload.optInt("exit_code", 0) != 0) return payload.toString()
        val generated = payload.optJSONArray("generated_files") ?: return payload.toString()
        val registeredIds = org.json.JSONArray()
        for (index in 0 until generated.length()) {
            if (registeredIds.length() >= MAX_AUTO_REGISTERED_TERMINAL_FILES) break
            val item = generated.optJSONObject(index) ?: continue
            val root = roots.elementAtOrNull(item.optInt("root_index", -1)) ?: continue
            if (root.ownedByRun != owner.runId.value || root.environment != item.optString("environment") ||
                !item.has("source_sha256") || !root.directory.invariantSeparatorsPath.endsWith("/" + WorkspaceLayout.outputRelative(owner.runId.value))) continue
            val source = VerifiedFileDelivery.inRoot(root.directory, File(root.directory, item.optString("path"))) ?: continue
            if (!isAutoDeliverableTerminalFile(source, root.deliverableExtensionsOnly)) continue
            val receipt = VerifiedFileDelivery.register(context, source,
                VerifiedFileDelivery.Owner(owner.runId.value, owner.projectId, subjectType, subjectId),
                item, automatic = true)
            if (!receipt.optBoolean("delivery_verified") || !receipt.optBoolean("subject_verified")) continue
            if (registeredIds.length() == 0) {
                for (key in listOf("artifact_id", "label", "bytes", "sha256", "mime_type", "delivery_verified",
                        "subject_verified", "publication", "visible_uri", "visible_path", "artifact_registration")) {
                    if (receipt.has(key)) payload.put(key, receipt.get(key))
                }
            }
            registeredIds.put(receipt.getString("artifact_id"))
        }
        if (registeredIds.length() > 0) payload.put("auto_registered_artifact_ids", registeredIds)
        return payload.toString()
    }
    /** Raw command logs remain private workspace artifacts, including logs of failed builds. */
    private fun registerTerminalLogs(
        context: Context, call: AgentToolProtocol.ToolCall, payload: JSONObject,
        owner: io.github.zhh_lgtm.nexo.kernel.api.RunRequest, subjectType: String, subjectId: String,
    ) {
        val run = owner.runId.value
        val root = WorkspaceLayout.workspace(context.filesDir).canonicalFile
        val logs = File(root, ".terminal-logs/" + WorkspaceLayout.outputRelative(run).substringAfterLast('/'))
        for (channel in listOf("stdout", "stderr")) {
            val path = payload.optString(channel + "_path").takeIf { it.isNotBlank() } ?: continue
            val file = File(path)
            if (file.parentFile != logs || file.canonicalFile != file || !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) ||
                !file.name.endsWith("-$channel.log") || file.length() != payload.optLong(channel + "_bytes")) continue
            val now = System.currentTimeMillis()
            val id = fileArtifactId(run, call.id, path)
            val artifact = NexoArtifactLedger(context).record(ArtifactRecord(
                id, run, file.relativeTo(root).invariantSeparatorsPath, file.name, "terminal_log",
                ArtifactStatus.VERIFIED, now, now, owner.projectId, subjectType, subjectId, "workspace",
                "text/plain", file.length(),
            ))
            payload.put(channel + "_artifact_id", artifact.id)
        }
    }
    private fun mirrorFileIntoWorkspace(
        workspaceRoot: File,
        runId: String,
        callId: String,
        index: Int,
        source: File,
    ): File? {
        return try {
        if (source.length() <= 0L || source.length() > MAX_MIRROR_BYTES) return null
        val folder = RunArtifactDirectory.prepareCapture(workspaceRoot, runId, mirror = true)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$callId\u0000$index\u0000${source.absolutePath}".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }.take(12)
        val safeName = source.name.replace(Regex("[\\p{Cntrl}\\\\/:*?\"<>|]"), "_").trim('.', ' ').take(120)
            .ifBlank { "file-$index" }
        val target = folder.resolve("$digest-$safeName")
        if (Files.isSymbolicLink(target.toPath()) || target.canonicalFile != target) return null
        io.github.mangi.nexo.core.StoragePressure.beforeWrite(folder, source.length())
        val temporary = Files.createTempFile(folder.toPath(), ".mirror-", ".partial")
        try {
            Files.copy(source.toPath(), temporary, NOFOLLOW_LINKS, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            Files.move(temporary, target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
        if (!Files.isRegularFile(target.toPath(), NOFOLLOW_LINKS)) return null
        target
    } catch (cancelled: java.util.concurrent.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
    }

    private fun fileArtifactId(runId: String, callId: String, path: String): String = "artifact-" +
        MessageDigest.getInstance("SHA-256").digest("$runId\u0000$callId\u0000$path".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun fileResult(context: Context, call: AgentToolProtocol.ToolCall, raw: String, subjectType: String?, subjectId: String?,
        linuxWorkspace: Pair<String, String>? = null, linuxRootfsPath: String? = null,
    ): String = registerReceipt(context, call, raw, subjectType, subjectId, linuxWorkspace, linuxRootfsPath,
        transportAttachment = false)

    private fun registerReceipt(
        context: Context, call: AgentToolProtocol.ToolCall, raw: String, subjectType: String?, subjectId: String?,
        linuxWorkspace: Pair<String, String>? = null, linuxRootfsPath: String? = null,
        transportAttachment: Boolean,
    ): String {
        if (call.name !in setOf("write_file", "edit_file", "copy_file", "move_file", "delete_file", "voice_synthesize")) return raw
        val result = runCatching { JSONObject(raw) }.getOrNull()?.takeIf { it.optBoolean("ok") } ?: return raw
        val receiptPath = result.optString("path").takeIf {
            if (linuxWorkspace != null) it.startsWith('/') else File(it).isAbsolute
        } ?: return raw
        try {
            val workspaceFile = WorkspaceLayout.workspace(context.filesDir).canonicalFile
            val workspace = workspaceFile.toPath()
            fun mutationPath(value: String): File? = if (linuxWorkspace != null) {
                linuxWorkspaceFile(value, linuxWorkspace.first, linuxWorkspace.second, workspaceFile)
            } else {
                File(value).takeIf { it.isAbsolute }?.canonicalFile
                    ?.takeIf { it.toPath().startsWith(workspace) }
            }
            if (call.name == "delete_file" && result.optBoolean("deleted")) {
                mutationPath(receiptPath)?.let { WorkspaceArtifactStore(context).workspaceChanged(it) }
                return result.toString()
            }
            if (call.name == "move_file") {
                val source = mutationPath(result.optString("moved_from"))
                val destination = mutationPath(receiptPath)
                if (source != null && destination != null) {
                    WorkspaceArtifactStore(context).workspaceChanged(source, destination)
                }
            }
            val request = RunExecutionScope.current()?.executionIdentity ?: return raw
            val path = if (linuxWorkspace != null) {
                linuxWorkspaceFile(receiptPath, linuxWorkspace.first, linuxWorkspace.second, workspaceFile)?.path
                    ?: linuxRootfsMirroredFile(receiptPath, linuxRootfsPath, workspaceFile, request.runId.value, call.id)?.path
                    ?: return result.put("artifact_registration", "requires_deliver_file").toString()
            } else receiptPath
            val produced = File(path).canonicalFile.toPath()
            if (!produced.toFile().isFile) {
                return if (linuxWorkspace != null) result.put("artifact_registration", "requires_deliver_file").toString() else raw
            }
            val lowerName = produced.fileName.toString().lowercase()
            if (!transportAttachment && call.name != "voice_synthesize" &&
                listOf(".tmp", ".partial", ".part", ".crdownload", ".temp", ".pyc", ".o", ".class")
                    .any { lowerName.endsWith(it) }) {
                return result.put("artifact_registration", "filtered_temporary").toString()
            }
            val localWorkspace = produced.startsWith(workspace)
            if (transportAttachment && (!localWorkspace || File(path).toPath() != produced)) {
                return result.put("artifact_registration", "unavailable").toString()
            }
            if (!transportAttachment && call.name != "voice_synthesize") {
                if (!localWorkspace) return result.put("artifact_registration", "requires_deliver_file")
                    .put("delivery_error", "DELIVERY_OUTSIDE_WORKSPACE").toString()
                return VerifiedFileDelivery.register(context, File(path),
                    VerifiedFileDelivery.Owner(request.runId.value, request.projectId, subjectType.takeIf { subjectId != null }, subjectId),
                    result, automatic = false).toString()
            }
            val relative = if (localWorkspace) workspace.relativize(produced).toString().replace(File.separatorChar, '/') else path
            val id = fileArtifactId(request.runId.value, call.id, path)
            val now = System.currentTimeMillis()
            val artifact = NexoArtifactLedger(context).record(ArtifactRecord(id, request.runId.value, relative,
                result.optString("label").takeIf(String::isNotBlank)?.take(255) ?: File(path).name,
                result.optString("kind", "file"), ArtifactStatus.VERIFIED, now, now, request.projectId,
                subjectType.takeIf { subjectId != null }, subjectId, if (localWorkspace) "workspace" else "device",
                result.optString("mime_type").takeIf(String::isNotBlank) ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(File(path).extension.lowercase()),
                result.optLong("size_bytes", result.optLong("bytes", -1)).takeIf { it >= 0 }))
            result.put("artifact_id", artifact.id)
            result.put("mime_type", artifact.mediaType)
            return GeneratedFilesPublicationStore.attachReceipt(context, artifact.id, result).toString()
        } catch (cancelled: java.util.concurrent.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return result.put("artifact_registration", "unavailable").toString()
        }
    }

    internal fun linuxWorkspaceFile(path: String, guestRoot: String, hostRoot: String, privateRoot: File): File? = runCatching {
        fun components(value: String): List<String>? {
            if (!value.startsWith('/') || '\\' in value || ':' in value || '\u0000' in value) return null
            val parts = mutableListOf<String>()
            for (part in value.split('/')) when (part) {
                "", "." -> Unit
                ".." -> if (parts.isEmpty()) return null else parts.removeAt(parts.lastIndex)
                else -> parts.add(part)
            }
            return parts
        }
        val rootParts = components(guestRoot) ?: return null
        val pathParts = components(path) ?: return null
        if (rootParts.isEmpty() || pathParts.size <= rootParts.size || pathParts.take(rootParts.size) != rootParts) return null
        val host = File(hostRoot).canonicalFile.toPath()
        val target = pathParts.drop(rootParts.size).fold(host.toFile()) { parent, part -> File(parent, part) }
        if (target.canonicalFile != target) return null
        if (!target.toPath().startsWith(host) || !target.toPath().startsWith(privateRoot.canonicalFile.toPath())) return null
        target
    }.getOrNull()

    /** Byte attachments came from a transport response, not paths or downloads claimed by remote prose. */
    fun externalResult(context: Context, call: AgentToolProtocol.ToolCall, result: AgentToolProtocol.ToolResult,
        subjectType: String?, subjectId: String?): AgentToolProtocol.ToolResult {
        if (result.files.isEmpty()) return result
        val owner = RunExecutionScope.current()?.executionIdentity ?: return result.copy(files = emptyList())
        val payload = runCatching { JSONObject(result.content) }.getOrNull()
            ?: JSONObject().put("ok", true).put("text", result.content)
        if (!payload.optBoolean("ok", true)) return result.copy(files = emptyList())
        val attached = org.json.JSONArray()
        val references = mutableListOf<RunArtifactReference>()
        var total = 0L
        for ((index, item) in result.files.take(8).withIndex()) {
            total += item.bytes.size
            if (item.bytes.isEmpty() || item.bytes.size > 8 * 1024 * 1024 || total > 16 * 1024 * 1024) {
                payload.put("artifact_registration", "size_limit"); continue
            }
            try {
                val root = WorkspaceLayout.workspace(context.filesDir).canonicalFile
                val folder = RunArtifactDirectory.prepareCapture(root, owner.runId.value)
                val mediaType = NexoArtifactMedia.detectedMimeType(item.mediaType, item.name, header = item.bytes.copyOf(minOf(item.bytes.size, 512)))
                val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mediaType).orEmpty()
                val name = item.name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\p{Cntrl}\\\\/:*?\"<>|]"), "_")
                    .trim('.', ' ').take(120).ifBlank { "result-${index + 1}" + if (extension.isBlank()) ".bin" else ".$extension" }
                val digest = MessageDigest.getInstance("SHA-256").digest((call.id + "\u0000" + index).toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it.toInt() and 255) }.take(16)
                val file = folder.resolve("$digest-$name")
                val writeCall = call.copy(name = "write_file", id = "${call.id}:attachment:$index")
                val id = fileArtifactId(owner.runId.value, writeCall.id, file.absolutePath)
                val prior = NexoArtifactLedger(context).find(id)
                if (prior != null && (prior.status != ArtifactStatus.VERIFIED || prior.subjectId != subjectId ||
                        prior.subjectType != subjectType.takeIf { subjectId != null } || prior.projectId != owner.projectId)) {
                    payload.put("artifact_registration", "content_conflict")
                    continue
                }
                if (!storeAttachment(context, file.toPath(), item.bytes, allowCreate = prior == null)) {
                    payload.put("artifact_registration", "content_conflict")
                    continue
                }
                if (prior == null) {
                    val receipt = JSONObject().put("ok", true).put("path", file.absolutePath).put("label", name)
                        .put("kind", "file").put("mime_type", mediaType).put("bytes", item.bytes.size)
                    check(JSONObject(registerReceipt(context, writeCall, receipt.toString(), subjectType, subjectId,
                        transportAttachment = true)).getString("artifact_id") == id)
                } else {
                    GeneratedFilesPublicationStore.publishIfNeeded(context, prior)
                }
                attached.put(JSONObject().put("id", id).put("name", name).put("path", file.absolutePath)
                    .put("media_type", mediaType).put("size_bytes", item.bytes.size))
                references += RunArtifactReference(id, name, mediaType)
            } catch (cancelled: java.util.concurrent.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                payload.put("artifact_registration", "unavailable")
            }
        }
        if (attached.length() > 0) {
            payload.put("artifacts", attached)
            payload.put("artifact_id", attached.getJSONObject(0).getString("id"))
        }
        return result.copy(content = payload.toString(), files = emptyList(), artifacts = references)
    }

    private val attachmentLocks = Array(32) { Any() }

    private fun storeAttachment(context: Context, path: Path, bytes: ByteArray, allowCreate: Boolean): Boolean {
        val slot = Math.floorMod(path.toString().hashCode(), attachmentLocks.size)
        val locks = context.filesDir.resolve("attachment-locks").toPath()
        Files.createDirectories(locks)
        return synchronized(attachmentLocks[slot]) {
            java.io.RandomAccessFile(locks.resolve("$slot.lock").toFile(), "rw").use { file ->
                file.channel.lock().use { storeAttachmentLocked(path, bytes, allowCreate) }
            }
        }
    }

    private fun storeAttachmentLocked(path: Path, bytes: ByteArray, allowCreate: Boolean): Boolean {
        val noFollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
        if (allowCreate && Files.notExists(path, noFollow)) {
            try {
                io.github.mangi.nexo.core.StoragePressure.beforeWrite(path.parent.toFile(), bytes.size.toLong())
                val temporary = Files.createTempFile(path.parent, ".attachment-", ".partial")
                try {
                    java.nio.channels.FileChannel.open(temporary, java.nio.file.StandardOpenOption.WRITE).use { channel ->
                        val buffer = java.nio.ByteBuffer.wrap(bytes)
                        while (buffer.hasRemaining()) channel.write(buffer)
                        channel.force(true)
                    }
                    Files.move(temporary, path)
                } finally {
                    Files.deleteIfExists(temporary)
                }
                return true
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                // Another writer owns this name; compare its bytes below.
            }
        }
        if (!Files.isRegularFile(path, noFollow) || Files.size(path) != bytes.size.toLong()) return false
        return Files.newInputStream(path, noFollow).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var offset = 0
            while (offset < bytes.size) {
                val count = input.read(buffer, 0, minOf(buffer.size, bytes.size - offset))
                if (count <= 0) return@use false
                for (i in 0 until count) if (buffer[i] != bytes[offset + i]) return@use false
                offset += count
            }
            input.read() == -1
        }
    }

    fun modelResult(context: Context, runId: String, round: Int, files: List<AgentToolProtocol.ToolFile>,
        subjectType: String?, subjectId: String?): List<RunArtifactReference> = externalResult(context,
        AgentToolProtocol.ToolCall("model:$runId:$round", "model_output", "{}"),
        AgentToolProtocol.ToolResult("{\"ok\":true}", files = files), subjectType, subjectId).artifacts

    private fun linuxRootfsMirroredFile(
        guestPath: String,
        linuxRootfsPath: String?,
        workspaceRoot: File,
        runId: String,
        callId: String,
    ): File? = runCatching {
        val rootfsDir = linuxRootfsPath?.takeIf(String::isNotBlank)?.let(::File)?.canonicalFile
            ?.takeIf(File::isDirectory) ?: return@runCatching null
        if (!guestPath.startsWith('/') || '\\' in guestPath || ':' in guestPath || '\u0000' in guestPath) return@runCatching null
        val parts = mutableListOf<String>()
        for (part in guestPath.split('/')) when (part) {
            "", "." -> Unit
            ".." -> if (parts.isEmpty()) return@runCatching null else parts.removeAt(parts.lastIndex)
            else -> parts.add(part)
        }
        val first = parts.firstOrNull() ?: return@runCatching null
        val allowedTop = first in setOf("tmp", "root", "home") ||
            (first == "var" && parts.getOrNull(1) == "tmp")
        if (!allowedTop || parts.size < 2) return@runCatching null
        val hostFile = VerifiedFileDelivery.inRoot(rootfsDir, parts.fold(rootfsDir) { parent, part -> File(parent, part) })
            ?: return@runCatching null
        if (!hostFile.toPath().startsWith(rootfsDir.toPath()) || !hostFile.isFile || Files.isSymbolicLink(hostFile.toPath())) {
            return@runCatching null
        }
        mirrorFileIntoWorkspace(workspaceRoot, runId, callId, 0, hostFile)
    }.getOrNull()

    private const val MAX_AUTO_REGISTERED_TERMINAL_FILES = 16
    private const val MAX_MIRROR_BYTES = 50L * 1024 * 1024
}
