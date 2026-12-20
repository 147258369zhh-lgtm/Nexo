package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import android.content.Context
import android.webkit.MimeTypeMap
import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.json.JSONObject

/** 同一来源的写入和登记使用同一把锁。附件指向只创建一次的版本副本，后续覆盖原文件不改旧消息。 */
object VerifiedFileDelivery {
    private val locks = Array(64) { Any() }

    fun <T> locked(name: String, action: () -> T): T =
        synchronized(locks[Math.floorMod(File(name).name.lowercase().hashCode(), locks.size)], action)

    fun inRoot(root: File, candidate: File): File? = runCatching {
        val base = root.canonicalFile.toPath()
        val file = candidate.absoluteFile.toPath()
        if (!file.startsWith(base) || file == base || file.normalize() != file) return null
        var cursor = base
        for (part in base.relativize(file)) {
            cursor = cursor.resolve(part)
            if (Files.isSymbolicLink(cursor)) return null
        }
        if (file.toFile().canonicalFile.toPath() != file || !Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        file.toFile()
    }.getOrNull()

    data class Owner(val run: String, val project: String?, val type: String?, val id: String?)

    fun register(
        context: Context, source: File, owner: Owner, receipt: JSONObject,
        automatic: Boolean, explicit: Boolean = false,
    ): JSONObject = locked(source.name) {
        fun failed(code: String): JSONObject {
            receipt.remove("artifact_id")
            if (explicit) receipt.put("ok", false).put("code", code)
            return receipt.put("artifact_registration", "requires_deliver_file").put("delivery_error", code)
                .put("delivery_verified", false).put("subject_verified", false)
        }
        try {
            val workspace = WorkspaceLayout.workspace(context.filesDir).canonicalFile
            val original = inRoot(workspace, source) ?: return@locked failed("DELIVERY_OUTSIDE_WORKSPACE")
            val relative = original.relativeTo(workspace).invariantSeparatorsPath
            if (relative.length > 1024 || relative.startsWith("artifacts/delivered/")) {
                return@locked failed("DELIVERY_PATH_INVALID")
            }
            val outputKey = relative.split('/').let { parts ->
                val index = parts.indexOf(WorkspaceLayout.OUTPUT_ROOT)
                if (index < 0) null else parts.getOrNull(index + 1)
            }
            if (outputKey != null && outputKey != WorkspaceLayout.outputRelative(owner.run).substringAfter('/')) {
                return@locked failed("DELIVERY_SUBJECT_MISMATCH")
            }
            val size = original.length()
            if (size <= 0L) return@locked failed("DELIVERY_EMPTY")
            if (receipt.optLong("size_bytes", size) != size) return@locked failed("DELIVERY_FILE_CHANGED")
            val hash = digest(original.toPath())
            if (receipt.has("source_sha256") && receipt.optString("source_sha256") != hash) {
                return@locked failed("DELIVERY_FILE_CHANGED")
            }
            val scope = listOf(owner.type, owner.id, owner.project).joinToString("\u0000")
            val ownerKey = hashOf(scope)
            val versionKey = hashOf("$relative\u0000$hash")
            // 只保存散列，已由另一会话写出的同一版本不能被另一个会话凭共享目录候选重新认领。
            val provenance = File(context.noBackupFilesDir, "nexo-delivery-origins")
            val marker = File(provenance, versionKey)
            if (explicit && marker.isFile && marker.readText() != ownerKey) {
                return@locked failed("DELIVERY_SUBJECT_MISMATCH")
            }
            if (!explicit || !marker.exists()) {
                Files.createDirectories(provenance.toPath())
                marker.writeText(ownerKey)
            }
            val id = "artifact-" + hashOf(owner.run + "\u0000" + ownerKey + "\u0000" + versionKey)
            val target = File(workspace, "artifacts/delivered/$id/" + original.name)
            val path = target.relativeTo(workspace).invariantSeparatorsPath
            var parent = workspace.toPath()
            for (part in parent.relativize(target.parentFile!!.toPath())) {
                parent = parent.resolve(part)
                if (Files.notExists(parent, NOFOLLOW_LINKS)) {
                    try { Files.createDirectory(parent) } catch (_: java.nio.file.FileAlreadyExistsException) { }
                }
                check(Files.isDirectory(parent, NOFOLLOW_LINKS))
            }
            if (Files.notExists(target.toPath(), NOFOLLOW_LINKS)) {
                val temporary = Files.createTempFile(parent, ".capture-", ".partial")
                try {
                    Files.newInputStream(original.toPath(), NOFOLLOW_LINKS).use { input ->
                        Files.newOutputStream(temporary, NOFOLLOW_LINKS).use { output -> input.copyTo(output, 64 * 1024) }
                    }
                    if (Files.size(temporary) != size || digest(temporary) != hash) {
                        return@locked failed("DELIVERY_FILE_CHANGED")
                    }
                    if (!validContent(temporary, original.extension.lowercase())) return@locked failed("DELIVERY_INVALID_CONTENT")
                    Files.move(temporary, target.toPath())
                } finally {
                    Files.deleteIfExists(temporary)
                }
            }
            val snapshot = inRoot(workspace, target) ?: return@locked failed("DELIVERY_READBACK_FAILED")
            if (snapshot.length() != size || digest(snapshot.toPath()) != hash ||
                !validContent(snapshot.toPath(), original.extension.lowercase())) {
                return@locked failed("DELIVERY_READBACK_FAILED")
            }
            val ledger = NexoArtifactLedger(context)
            val now = System.currentTimeMillis()
            val mime = receipt.optString("mime_type").takeIf(String::isNotBlank)
                ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(original.extension.lowercase())
            val label = receipt.optString("label").substringAfterLast('/').substringAfterLast('\\')
                .trim().take(255).ifEmpty { original.name }
            val previous = ledger.find(id)
            if (previous == null) {
                ledger.record(ArtifactRecord(id, owner.run, path, label, "file", ArtifactStatus.VERIFIED,
                    now, now, owner.project, owner.type, owner.id, "workspace", mime, size))
            }
            val read = ledger.find(id) ?: return@locked failed("DELIVERY_READBACK_FAILED")
            if (read.runId != owner.run || read.projectId != owner.project || read.subjectType != owner.type ||
                read.subjectId != owner.id || read.location != "workspace" || read.path != path ||
                read.sizeBytes != size || read.status != ArtifactStatus.VERIFIED) {
                return@locked failed("DELIVERY_SUBJECT_MISMATCH")
            }
            val uri = VerifiedArtifactFiles(context).readableUri(id) ?: return@locked failed("DELIVERY_READBACK_FAILED")
            if (File(java.net.URI(uri)) != snapshot || digest(snapshot.toPath()) != hash) {
                return@locked failed("DELIVERY_READBACK_FAILED")
            }
            val hasSubject = !owner.type.isNullOrBlank() && !owner.id.isNullOrBlank()
            receipt.put("artifact_id", id).put("label", read.label).put("bytes", size)
                .put("sha256", hash).put("mime_type", read.mediaType ?: JSONObject.NULL)
                .put("artifact_registration", if (automatic) "auto_registered" else "registered")
                .put("delivery_verified", true).put("subject_verified", hasSubject)
            if (explicit) receipt.put("path", relative)
            try {
                if (previous != null && explicit) runCatching { GeneratedFilesPublicationStore.publishIfNeeded(context, read) }
                GeneratedFilesPublicationStore.attachReceipt(context, id, receipt)
            } catch (_: Exception) {
                receipt.put("publication", "failed").put("message", "会话文件可用，归档未成功。")
            }
        } catch (_: Exception) {
            failed("DELIVERY_READBACK_FAILED")
        }
    }

    private fun hashOf(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).hex()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    fun digest(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().hex()
    }

    /** 校验文件能打开和基本结构，业务数值必须另行核对。 */
    internal fun validContent(path: Path, ext: String): Boolean = runCatching {
        when (ext) {
            "xlsx", "docx", "pptx", "zip" -> ZipFile(path.toFile()).use { archive ->
                if (ext == "zip") return@use archive.size() > 0
                val main = when (ext) {
                    "xlsx" -> "xl/workbook.xml"
                    "docx" -> "word/document.xml"
                    else -> "ppt/presentation.xml"
                }
                val required = mutableListOf("[Content_Types].xml", "_rels/.rels", main)
                if (ext == "xlsx") {
                    required += "xl/_rels/workbook.xml.rels"
                    required += archive.entries().asSequence().firstOrNull {
                        it.name.startsWith("xl/worksheets/") && it.name.endsWith(".xml") && !it.isDirectory
                    }?.name ?: return@use false
                }
                required.all { name ->
                    val entry = archive.getEntry(name) ?: return@all false
                    if (entry.size !in 1..64L * 1024 * 1024) return@all false
                    archive.getInputStream(entry).use { stream ->
                        val parser = org.xmlpull.v1.XmlPullParserFactory.newInstance().newPullParser()
                        parser.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
                        parser.setInput(stream, null)
                        var root: String? = null
                        while (parser.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                            if (parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG && root == null) root = parser.name.substringAfter(':')
                            parser.next()
                        }
                        root == when (name) {
                            "[Content_Types].xml" -> "Types"
                            "_rels/.rels", "xl/_rels/workbook.xml.rels" -> "Relationships"
                            "xl/workbook.xml" -> "workbook"
                            "word/document.xml" -> "document"
                            "ppt/presentation.xml" -> "presentation"
                            else -> "worksheet"
                        }
                    }
                }
            }
            "md", "markdown", "txt", "csv", "tsv" -> {
                val sample = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(64 * 1024) }
                val text = sample.toString(Charsets.UTF_8).trim().removePrefix("\uFEFF").trim()
                text.isNotBlank() && '\u0000' !in text && (ext !in setOf("md", "markdown") ||
                    !Regex("""(?i)^(?:#*\s*)?(?:TODO|TBD|placeholder|待补充|占位符|此处填写|\.{3})[。.! ]*$""").matches(text))
            }
            "pdf" -> Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(5).decodeToString() == "%PDF-" }
            else -> Files.size(path) > 0
        }
    }.getOrDefault(false)
}
