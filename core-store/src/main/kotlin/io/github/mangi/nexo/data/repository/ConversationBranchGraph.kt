package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.db.openTextStream
import androidx.room.RoomDatabase
import io.github.mangi.nexo.data.db.ConversationDao
import io.github.mangi.nexo.storage.withTransaction
import io.github.mangi.nexo.data.db.ConversationBranchEntity
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 图结构诊断导出不包含会话标题、消息正文、工具参数、凭据或附件。 */
object ConversationBranchGraph {
    const val MAX_NODES = 4096
    const val MAX_BYTES = 2L * 1024 * 1024
    private val json = Json { encodeDefaults = true }

    suspend fun collect(
        db: RoomDatabase,
        dao: ConversationDao,
        conversationId: String?,
        allFamilies: Boolean,
    ): List<ConversationBranchEntity> = db.withTransaction {
        val family = conversationId?.let { dao.branch(it)?.familyId ?: it }
        val result = mutableListOf<ConversationBranchEntity>()
        var offset = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val rows = dao.branchesPage(128, offset)
            rows.filterTo(result) { allFamilies || it.familyId == family }
            if (result.size > MAX_NODES) throw IOException("BRANCH_GRAPH_TOO_LARGE")
            if (rows.size < 128) break
            offset += rows.size
        }
        if (!allFamilies && result.isEmpty()) conversationId?.let { id ->
            dao.conversation(id)?.let { result += ConversationBranchEntity(id, id, createdAt = it.createdAt) }
        }
        result
    }

    suspend fun writeDocument(output: OutputStream, nodes: List<ConversationBranchEntity>) {
        require(nodes.size <= MAX_NODES)
        var bytes = 0L
        fun write(text: String) {
            val data = text.toByteArray(Charsets.UTF_8)
            bytes += data.size
            if (bytes > MAX_BYTES) throw IOException("BRANCH_GRAPH_TOO_LARGE")
            output.write(data)
        }
        write("{\"type\":\"nexo_conversation_branch_graph\",\"version\":1,\"privacy\":\"structure_only_no_titles_messages_credentials_or_attachments\",\"nodes\":[")
        nodes.forEachIndexed { i, node ->
            currentCoroutineContext().ensureActive()
            if (i > 0) write(",")
            write(json.encodeToString(node))
        }
        write("]}")
        output.flush()
    }

    suspend fun sourceExcerpt(db: RoomDatabase, dao: ConversationDao, conversationId: String?, messageId: String?): List<ConversationMessageEntity> =
        withContext(Dispatchers.IO) {
            if (conversationId == null || messageId == null) return@withContext emptyList()
            db.withTransaction {
                val row = dao.messageRow(conversationId, messageId) ?: return@withTransaction emptyList()
                dao.messageRowsRange(conversationId, (row.sortIndex - 2).coerceAtLeast(0), row.sortIndex + 2)
                    .map { message ->
                        val text = dao.openTextStream("conversation_messages", message.id, "content", message.content)
                            .reader(Charsets.UTF_8).use { reader ->
                                val preview = CharArray(640)
                                var length = 0
                                while (length < preview.size) {
                                    val count = reader.read(preview, length, preview.size - length)
                                    if (count < 0) break
                                    length += count
                                }
                                String(preview, 0, length)
                            }
                        message.copy(content = text, imagesJson = "[]")
                    }
            }
        }
}
