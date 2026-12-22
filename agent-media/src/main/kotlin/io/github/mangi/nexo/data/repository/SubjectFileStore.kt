package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import android.util.Base64
import io.github.mangi.nexo.agent.model.AgentFileReference
import io.github.mangi.nexo.agent.model.AgentFileReferenceKind
import io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.nexo.data.db.ConversationDao
import io.github.mangi.nexo.storage.MediaArtifactStore
import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus
import java.io.File
import java.security.MessageDigest
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray

data class SubjectInsightFile(
    val artifact: ArtifactRecord,
    val input: Boolean,
    val source: String,
    val readable: Boolean = false,
    val availability: String = "不可读",
    val directory: Boolean = false,
)

/** Files are admitted through explicit imports/attachments or the verified artifact ledger. */
abstract class SubjectFileStore(
    private val importDocument: (Context, Uri) -> AgentFileReference?,
    private val conversationDao: (Context) -> ConversationDao,
    private val meetingAttachments: (Context, String) -> Flow<Map<String, ConversationAttachments>>,
) {
    fun observeFiles(
        context: Context,
        type: String,
        id: String,
        refreshes: Flow<Unit> = flowOf(Unit),
    ): Flow<List<SubjectInsightFile>> {
        require(type in setOf("conversation", "meeting") && id.isNotBlank())
        val changes = WorkspaceArtifactStore(context).observeChanges()
        // Outputs change independently of attachments. Reuse the last directory list when
        // the index changes instead of restoring the entire conversation on each delivery.
        val inputs = if (type == "meeting") {
            meetingAttachments(context, id).conflate().map { scanInputs(context, type, id, it) }
        } else {
            // Edits can replace attachments without changing the row count.
            conversationDao(context).userMessageChanges(id).conflate().map { scanInputs(context, type, id) }
        }
        return combine(changes, inputs, refreshes) { _, directories, _ -> directories }
            .conflate()
            .map { readLedger(context, type, id, it) }
            .flowOn(Dispatchers.IO)
    }

    suspend fun importDocuments(context: Context, type: String, id: String, uris: List<Uri>): Int = withContext(Dispatchers.IO) {
        require(type in setOf("conversation", "meeting") && id.isNotBlank())
        var imported = 0
        uris.forEach { uri ->
            currentCoroutineContext().ensureActive()
            val reference = importDocument(context, uri)
                ?: error("无法导入所选文件；已成功导入 $imported 个文件")
            persistReferences(context, type, id, listOf(reference))
            imported++
        }
        imported
    }

    suspend fun persistReferences(context: Context, type: String, id: String, references: List<AgentFileReference>) = withContext(Dispatchers.IO) {
        require(type in setOf("conversation", "meeting") && id.isNotBlank())
        references.filter { it.kind == AgentFileReferenceKind.File }.forEach { reference ->
            check(admit(context, type, id, reference.absolutePath, reference.displayName) != null) { "无法读取所选文件" }
        }
    }

    suspend fun files(context: Context, type: String, id: String): List<SubjectInsightFile> = withContext(Dispatchers.IO) {
        require(type in setOf("conversation", "meeting") && id.isNotBlank())
        readLedger(context, type, id, scanInputs(context, type, id))
    }

    private suspend fun scanInputs(
        context: Context,
        type: String,
        id: String,
        meeting: Map<String, ConversationAttachments>? = null,
    ): List<SubjectInsightFile> {
        val directories = mutableListOf<SubjectInsightFile>()
        suspend fun collectReferences(references: List<AgentFileReference>) {
            references.filter { it.kind == AgentFileReferenceKind.File }.forEach { reference ->
                // Historical attachments may no longer be readable; keep the rest visible.
                currentCoroutineContext().ensureActive()
                readAttachment { admit(context, type, id, reference.absolutePath, reference.displayName) }
            }
            references.filter { it.kind == AgentFileReferenceKind.Directory }.forEach { reference ->
                val readable = readAttachment { File(reference.absolutePath).let { it.isDirectory && it.canRead() } } ?: false
                directories += SubjectInsightFile(
                    ArtifactRecord(id = "directory-${digest("$type:$id:${reference.absolutePath}")}", runId = "subject-directory",
                        path = reference.absolutePath, label = reference.displayName, kind = "directory",
                        status = ArtifactStatus.PENDING, createdAt = 0L, subjectType = type, subjectId = id, location = "device"),
                    input = true, source = "输入栏目录引用", readable = false,
                    availability = if (readable) "目录引用 · 不展开、预览或导出目录内容" else "目录引用 · 已失效或当前权限不可读",
                    directory = true,
                )
            }
        }
        if (type == "meeting") {
            (meeting ?: meetingAttachments(context, id).first()).values.forEach { attachments ->
                collectReferences(attachments.files.map { it.reference })
                attachments.images.forEachIndexed { index, image -> admitImageSafely(context, type, id, image.dataUrl.ifBlank { image.uri }, index) }
            }
        } else {
            // Subject-specific bounded pages avoid loading unrelated conversations or huge history at once.
            val dao = conversationDao(context)
            var offset = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val messages = dao.userAttachmentPage(id, 100, offset)
                messages.forEach { message ->
                    currentCoroutineContext().ensureActive()
                    collectReferences(AgentFileReferencePromptCodec.parse(message.content).references)
                    val images = try {
                        JSONArray(message.images)
                    } catch (_: org.json.JSONException) {
                        JSONArray()
                    }
                    for (index in 0 until images.length()) admitImageSafely(context, type, id, images.optString(index), index)
                }
                if (messages.size < 100) break
                offset += messages.size
            }
        }
        return directories
    }

    private suspend fun readLedger(
        context: Context,
        type: String,
        id: String,
        directories: List<SubjectInsightFile>,
    ): List<SubjectInsightFile> {
        val ledger = NexoArtifactLedger(context)
        return ledger.forSubject(type, id).map {
            currentCoroutineContext().ensureActive()
            val owner = if (type == "meeting") "当前会议室" else "当前会话"
            SubjectInsightFile(it, isInput(it), if (isInput(it)) "$owner 导入 / 输入栏附件" else "$owner 输出文件记录")
        }
            .map { entry -> val state = readability(context, entry.artifact); entry.copy(readable = state.first, availability = state.second) }
            .plus(directories)
            .distinctBy { Triple(it.input, it.artifact.location, it.artifact.path) }
    }

    private fun readability(context: Context, record: ArtifactRecord): Pair<Boolean, String> {
        if (record.status != ArtifactStatus.VERIFIED) return false to if (record.status == ArtifactStatus.FAILED) "验证失败 · 保留文件记录" else "尚未验证 · 保留文件记录"
        val readable = try {
            when (record.location) {
                "content" -> context.contentResolver.openInputStream(Uri.parse(record.path))?.use { it.read(); true } ?: false
                "workspace" -> {
                    val root = WorkspaceLayout.workspace(context.filesDir).canonicalFile
                    val file = File(root, record.path).canonicalFile
                    file.toPath().startsWith(root.toPath()) && file.isFile && file.canRead()
                }
                "device" -> File(record.path).let { it.isFile && it.canRead() }
                else -> false
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        return readable to if (readable) "可读 · 已验证记录" else "已失效或当前权限不可读 · 保留文件记录"
    }
    private fun isInput(record: ArtifactRecord) = record.kind == "input" || record.runId == "manual-import" || record.runId == "subject-import"

    private fun admit(context: Context, type: String, id: String, path: String, name: String): String? {
        val uri = Uri.parse(path)
        val actualPath = if (uri.scheme == "file") uri.path ?: return null else path
        val workspace = WorkspaceLayout.workspace(context.filesDir).canonicalFile
        val local = if (uri.scheme == "content") null else File(actualPath).canonicalFile
        val location = when {
            uri.scheme == "content" -> "content"
            local != null && local.toPath().startsWith(workspace.toPath()) -> "workspace"
            else -> "device"
        }
        val storedPath = if (location == "workspace") local!!.relativeTo(workspace).invariantSeparatorsPath else actualPath
        val size = if (local != null) {
            if (!local.isFile || !local.canRead()) return null
            local.length()
        } else null
        val key = "input-${digest("$type:$id:$location:$storedPath")}"
        val store = WorkspaceArtifactStore(context)
        if (store.find(key) != null) return key
        val header = if (local != null) local.inputStream().use { it.readNBytes(512) } else {
            context.contentResolver.openInputStream(uri)?.use { it.readNBytes(512) } ?: return null
        }
        val mime = NexoArtifactMedia.detectedMimeType(if (location == "content") context.contentResolver.getType(uri) else null, name, actualPath, header)
        store.record(runId = "subject-import", path = storedPath, label = name, kind = "input",
            status = WorkspaceArtifact.STATUS_VERIFIED, id = key, subjectType = type, subjectId = id,
            location = location, mediaType = mime, sizeBytes = size)
        return key
    }
    private fun admitImage(context: Context, type: String, id: String, reference: String, index: Int) {
        if (reference.isBlank()) return
        val path = when {
            MediaArtifactStore.isMediaRef(reference) -> {
                MediaArtifactStore.resolveToFile(context, reference)?.path ?: return
            }
            reference.startsWith("data:image/", true) -> {
                val maxImageBytes = RuntimeLimitsProvider.current().imageSingleMaxMb.toLong().coerceAtLeast(1L) * 1024L * 1024L
                val maxBase64Chars = (maxImageBytes * 4L / 3L + 4096L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val encoded = imagePayload(reference, maxBase64Chars) ?: return
                val directory = File(context.filesDir, "subject-input-images")
                check(directory.isDirectory || directory.mkdirs() || directory.isDirectory) { "无法保存输入图片" }
                val key = digest(reference)
                val target = AtomicFile(File(directory, "$key.image"))
                // AtomicFile does not synchronize concurrent scans of the same attachment.
                synchronized(imageLocks[key.first().digitToInt(16)]) {
                    if (!target.baseFile.isFile) {
                        val bytes = Base64.decode(encoded, Base64.DEFAULT)
                        require(bytes.isNotEmpty() && bytes.size.toLong() <= maxImageBytes)
                        val output = target.startWrite()
                        try {
                            output.write(bytes)
                            target.finishWrite(output)
                        } catch (failure: Throwable) {
                            target.failWrite(output)
                            throw failure
                        }
                    }
                }
                target.baseFile.path
            }
            else -> reference
        }
        admit(context, type, id, path, "输入图片 ${index + 1}")
    }

    private suspend fun admitImageSafely(context: Context, type: String, id: String, reference: String, index: Int) {
        currentCoroutineContext().ensureActive()
        readAttachment { admitImage(context, type, id, reference, index) }
    }

    private inline fun <T> readAttachment(block: () -> T): T? = try {
        block()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}

private val imageLocks = Array(16) { Any() }

internal fun imagePayload(reference: String, maxChars: Int): String? {
    val comma = reference.indexOf(',')
    val tag = ";base64"
    if (comma < tag.length || !reference.regionMatches(comma - tag.length, tag, 0, tag.length, ignoreCase = true)) return null
    if (reference.length - comma - 1 !in 1..maxChars) return null
    return reference.substring(comma + 1).takeUnless { it.isBlank() }
}
