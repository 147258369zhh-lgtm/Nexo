package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference

import android.content.Context
import android.webkit.MimeTypeMap
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus
import java.io.File
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import org.json.JSONObject

/** Reads the native file backend's receipt, never paths claimed in assistant prose. */
internal object RunArtifactCapture {
    internal data class TerminalScanRoot(
        val environment: String,
        val directory: File,
        val deliveryBasePath: String? = null,
        val mirrorToWorkspace: Boolean = false,
        val deliverableExtensionsOnly: Boolean = false,
        val ownedByRun: String? = null,
    )

    internal data class TerminalWorkspaceSnapshot(
        internal val entries: Map<Path, String>,
        internal val incomplete: Boolean = false,
        internal val reports: List<JSONObject> = emptyList(),
    )
    private data class Candidate(val rootIndex: Int, val relative: String, val file: File, val version: String)
    private data class TerminalScan(val files: Map<Path, Candidate>, val reports: List<JSONObject>) {
        val incomplete get() = reports.any { it.optBoolean("incomplete") }
    }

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

    internal fun recentTerminalFiles(
        roots: Collection<TerminalScanRoot>,
        since: Long,
        limit: Int = 24,
    ): List<JSONObject> {
        if (limit <= 0) return emptyList()
        val found = scanTerminalFiles(roots) { _, _, attrs -> attrs.lastModifiedTime().toMillis() >= since }
        return terminalDescriptors(found.files, roots).take(limit)
    }

    internal fun snapshotTerminalRoots(roots: Collection<TerminalScanRoot>): TerminalWorkspaceSnapshot {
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


    private fun scanTerminalFiles(
        roots: Collection<TerminalScanRoot>,
        include: (Path, String, BasicFileAttributes) -> Boolean,
    ): TerminalScan {
        val found = linkedMapOf<Path, Candidate>()
        val reports = mutableListOf<JSONObject>()
        val scanned = mutableSetOf<Path>()
        for ((index, root) in roots.withIndex()) {
            val base = runCatching { root.directory.canonicalFile.toPath() }.getOrNull()
            if (base != null && !scanned.add(base)) continue
            val report = JSONObject().put("root_index", index).put("environment", root.environment)
                .put("entry_limit", MAX_SCANNED_ENTRIES).put("depth_limit", MAX_SCAN_DEPTH)
            reports.add(report)
            var visited = 0
            var failures = 0
            var depth = 0
            var remainingHashBytes = if (root.ownedByRun == null) 2L * 1024 * 1024 else MAX_AUTO_REGISTER_BYTES
            var remainingHashFiles = if (root.ownedByRun == null) 96 else 24
            val queue = ArrayDeque<Pair<Path, Int>>()
            if (base == null || !Files.isDirectory(base, NOFOLLOW_LINKS) || Files.isSymbolicLink(root.directory.toPath())) {
                if (root.ownedByRun == null || root.directory.exists()) failures++
            } else queue.addLast(base to 0)
            // 按层访问。根目录的普通文件先于任何深层目录，任何一个根耗尽额度不影响下一个。
            while (queue.isNotEmpty()) {
                val (directory, level) = queue.removeFirst()
                var offset = 0
                try {
                    if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) { failures++; continue }
                    Files.newDirectoryStream(directory).use { children ->
                        for (file in children) {
                            if (visited >= MAX_SCANNED_ENTRIES) {
                                report.put("next_directory", base!!.relativize(directory).toString().replace(File.separatorChar, '/'))
                                    .put("next_offset", offset)
                                break
                            }
                            visited++
                            offset++
                            val name = file.fileName.toString()
                            val attrs = runCatching { Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
                                .getOrNull()
                            if (attrs == null) { failures++; continue }
                            if (attrs.isDirectory) {
                                if (name in EXCLUDED_DIRECTORIES || name == WorkspacePaths.ROOT ||
                                    name == "artifacts" && directory == base) continue
                                if (level + 1 >= MAX_SCAN_DEPTH) {
                                    if (depth++ == 0) report.put("depth_resume", base!!.relativize(file).toString().replace(File.separatorChar, '/'))
                                } else queue.addLast(file to level + 1)
                                continue
                            }
                            if (!attrs.isRegularFile || name.endsWith(".tmp", true) || name.endsWith(".partial", true)) continue
                            val value = file.toFile()
                            if (root.deliverableExtensionsOnly && !isAutoDeliverableTerminalFile(value, true)) continue
                            val shortHash = if (attrs.size() in 1..remainingHashBytes && remainingHashFiles > 0) {
                                remainingHashFiles--
                                remainingHashBytes -= attrs.size()
                                runCatching { VerifiedFileDelivery.digest(file) }.getOrElse { failures++; "" }
                            } else ""
                            val version = listOf(attrs.size(), attrs.lastModifiedTime(), attrs.fileKey(), shortHash).joinToString("|")
                            if (include(file, version, attrs)) {
                                val relative = base!!.relativize(file).toString().replace(File.separatorChar, '/')
                                found.putIfAbsent(file, Candidate(index, relative, value, version))
                            }
                        }
                    }
                    if (report.has("next_offset")) break
                } catch (_: Exception) { failures++ }
            }
            report.put("visited", visited).put("access_failures", failures).put("depth_skipped", depth)
                .put("incomplete", failures != 0 || depth != 0 || report.has("next_offset"))
        }
        return TerminalScan(found, reports)
    }

    private fun terminalDescriptors(
        found: Map<Path, Candidate>,
        roots: Collection<TerminalScanRoot>,
    ): List<JSONObject> = found.values.sortedWith(
        compareByDescending<Candidate> { roots.elementAt(it.rootIndex).ownedByRun != null }
            .thenByDescending { it.file.lastModified() }.thenBy { it.relative },
    ).map { item ->
        val root = roots.elementAt(item.rootIndex)
        val relative = item.relative
        JSONObject().put("root_index", item.rootIndex).put("environment", root.environment)
            .put("path", relative)
            .put("deliver_path", root.deliveryBasePath?.trimEnd('/')?.plus("/$relative") ?: relative)
            .put("size_bytes", item.file.length()).put("modified_at", item.file.lastModified())
            .apply {
                val hash = item.version.substringAfterLast('|')
                if (root.ownedByRun != null && hash.length == 64) put("source_sha256", hash)
            }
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
        val owner = RuntimeInvocationScope.controller?.executionIdentity ?: return wrappedRaw
        val payload = runCatching { JSONObject(wrappedRaw) }.getOrNull()
            ?.takeIf { it.optBoolean("ok") && it.optInt("exit_code", 0) == 0 } ?: return wrappedRaw
        val generated = payload.optJSONArray("generated_files") ?: return wrappedRaw
        val registeredIds = org.json.JSONArray()
        for (index in 0 until generated.length()) {
            if (registeredIds.length() >= MAX_AUTO_REGISTERED_TERMINAL_FILES) break
            val item = generated.optJSONObject(index) ?: continue
            val root = roots.elementAtOrNull(item.optInt("root_index", -1)) ?: continue
            if (root.ownedByRun != owner.runId.value || root.environment != item.optString("environment") ||
                !item.has("source_sha256") || !root.directory.invariantSeparatorsPath.endsWith("/" + WorkspacePaths.relative(owner.runId.value))) continue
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

    private fun isAutoDeliverableTerminalFile(file: File, deliverableExtensionsOnly: Boolean): Boolean {
        val name = file.name
        if (name.isBlank() || name.startsWith('.')) return false
        val size = file.length()
        if (size <= 0L || size > MAX_AUTO_REGISTER_BYTES) return false
        val lower = name.lowercase()
        if (lower in EXCLUDED_FILENAMES) return false
        if (EXCLUDED_SUFFIXES.any { lower.endsWith(it) }) return false
        if (!deliverableExtensionsOnly) return true
        val ext = file.extension.lowercase()
        return ext in DELIVERABLE_EXTENSIONS
    }

    private fun mirrorFileIntoWorkspace(
        workspaceRoot: File,
        runId: String,
        callId: String,
        index: Int,
        source: File,
    ): File? = runCatching {
        if (source.length() <= 0L || source.length() > MAX_MIRROR_BYTES) return@runCatching null
        val folder = workspaceRoot.resolve("artifacts/$runId/captured").canonicalFile
        if (!folder.toPath().startsWith(workspaceRoot.toPath())) return@runCatching null
        Files.createDirectories(folder.toPath())
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$callId\u0000$index\u0000${source.absolutePath}".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }.take(12)
        val safeName = source.name.replace(Regex("[\\p{Cntrl}\\\\/:*?\"<>|]"), "_").trim('.', ' ').take(120)
            .ifBlank { "file-$index" }
        val target = folder.resolve("$digest-$safeName").canonicalFile
        if (!target.toPath().startsWith(folder.toPath())) return@runCatching null
        Files.copy(source.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        target
    }.getOrNull()

    fun fileArtifactId(runId: String, callId: String, path: String): String = "artifact-" +
        MessageDigest.getInstance("SHA-256").digest("$runId\u0000$callId\u0000$path".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun fileResult(context: Context, call: AgentToolProtocol.ToolCall, raw: String, subjectType: String?, subjectId: String?,
        linuxWorkspace: Pair<String, String>? = null, linuxRootfsPath: String? = null,
        transportAttachment: Boolean = false): String {
        if (call.name !in setOf("write_file", "edit_file", "copy_file", "move_file", "voice_synthesize")) return raw
        val request = RuntimeInvocationScope.controller?.executionIdentity ?: return raw
        val result = runCatching { JSONObject(raw) }.getOrNull()?.takeIf { it.optBoolean("ok") } ?: return raw
        val receiptPath = result.optString("path").takeIf {
            if (linuxWorkspace != null) it.startsWith('/') else File(it).isAbsolute
        } ?: return raw
        try {
            val workspaceFile = WorkspacePaths.workspace(context.filesDir).canonicalFile
            val workspace = workspaceFile.toPath()
            val path = if (linuxWorkspace != null) {
                linuxWorkspaceFile(receiptPath, linuxWorkspace.first, linuxWorkspace.second, workspaceFile)?.path
                    ?: linuxRootfsMirroredFile(receiptPath, linuxRootfsPath, workspaceFile, request.runId.value, call.id)?.path
                    ?: return result.put("artifact_registration", "requires_deliver_file").toString()
            } else receiptPath
            val produced = File(path).canonicalFile.toPath()
            if (!produced.toFile().isFile) {
                return if (linuxWorkspace != null) result.put("artifact_registration", "requires_deliver_file").toString() else raw
            }
            val localWorkspace = produced.startsWith(workspace)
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
        val owner = RuntimeInvocationScope.controller?.executionIdentity ?: return result.copy(files = emptyList())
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
                val root = WorkspacePaths.workspace(context.filesDir).canonicalFile
                val folder = root.resolve("artifacts/${owner.runId.value}").canonicalFile
                check(folder.toPath().startsWith(root.toPath()))
                Files.createDirectories(folder.toPath())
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
                    check(JSONObject(fileResult(context, writeCall, receipt.toString(), subjectType, subjectId,
                        transportAttachment = true)).getString("artifact_id") == id)
                } else {
                    GeneratedFilesPublicationStore.publishIfNeeded(context, prior)
                }
                attached.put(JSONObject().put("id", id).put("name", name).put("path", file.absolutePath)
                    .put("media_type", mediaType).put("size_bytes", item.bytes.size))
                references += RunArtifactReference(id, name, mediaType)
            } catch (_: Exception) { payload.put("artifact_registration", "unavailable") }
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
                java.nio.channels.FileChannel.open(path, java.nio.file.StandardOpenOption.CREATE_NEW,
                    java.nio.file.StandardOpenOption.WRITE).use { channel ->
                    val buffer = java.nio.ByteBuffer.wrap(bytes)
                    while (buffer.hasRemaining()) channel.write(buffer)
                    channel.force(true)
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

    private const val MAX_SCAN_DEPTH = 8
    private const val MAX_SCANNED_ENTRIES = 4_000
    private const val MAX_AUTO_REGISTERED_TERMINAL_FILES = 16
    private const val MAX_AUTO_REGISTER_BYTES = 100L * 1024 * 1024
    private const val MAX_MIRROR_BYTES = 50L * 1024 * 1024
    private val EXCLUDED_DIRECTORIES = setOf(
        ".git", ".gradle", ".kotlin", ".analysis", ".cxx", "build", "node_modules", "__pycache__",
    )
    private val EXCLUDED_FILENAMES = setOf("thumbs.db", "desktop.ini")
    private val EXCLUDED_SUFFIXES = setOf(
        ".tmp", ".partial", ".lock", ".pyc", ".pyo", ".swp", ".swo", ".bak", ".o", ".a", ".class", ".d", ".pid", "~",
    )
    private val DELIVERABLE_EXTENSIONS = setOf(
        "pdf", "png", "jpg", "jpeg", "webp", "gif", "svg", "bmp",
        "csv", "tsv", "xlsx", "xls", "docx", "doc", "pptx", "ppt", "odt", "rtf",
        "md", "txt", "html", "htm", "json", "xml", "yaml", "yml",
        "zip", "tar", "gz", "tgz", "7z", "apk",
        "mp3", "wav", "ogg", "m4a", "flac", "mp4", "webm", "mov",
        "py", "js", "ts", "kt", "java", "c", "cpp", "h", "go", "rs", "sh", "sql", "tex",
    )
}
