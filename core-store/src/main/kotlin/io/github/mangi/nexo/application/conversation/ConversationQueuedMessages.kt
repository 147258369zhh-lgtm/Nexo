package io.github.mangi.nexo.application.conversation

import io.github.mangi.nexo.agent.model.readPluginRequestIds
import io.github.mangi.nexo.data.db.ConversationDao
import io.github.mangi.nexo.data.repository.ConversationAttachmentDrafts
import io.github.mangi.nexo.data.repository.ConversationAttachments
import org.json.JSONArray
import org.json.JSONObject

data class QueuedConversationMessage(
    val id: String,
    val content: String,
    val attachments: ConversationAttachments,
    val immediateInterrupt: Boolean,
    val sourcePluginIds: Set<String>,
    val sourcePluginRequestIds: Set<String>,
)

/** Local pending work owned by the conversation and committed with its transcript. */
object ConversationQueuedMessages {
    private const val TABLE = "conversations"
    private const val FIELD = "queued_messages_v1"

    suspend fun encode(items: List<QueuedConversationMessage>, attachments: ConversationAttachmentDrafts): String? {
        if (items.isEmpty()) return null
        val encoded = JSONArray()
        for (item in items) {
            val owned = attachments.materialize(item.attachments)
            encoded.put(JSONObject()
                .put("id", item.id)
                .put("text", item.content)
                .put("interrupt", item.immediateInterrupt)
                .put("sourcePluginIds", JSONArray(item.sourcePluginIds))
                .put("sourcePluginRequestIds", JSONArray(item.sourcePluginRequestIds))
                .put("attachments", JSONObject(attachments.encode(owned))))
        }
        return encoded.toString()
    }

    suspend fun write(dao: ConversationDao, id: String, document: String?) {
        if (document == null) dao.deleteTextChunks(TABLE, id, FIELD)
        else dao.storeText(TABLE, id, FIELD, document, forceChunks = true)
    }

    suspend fun read(dao: ConversationDao, id: String, attachments: ConversationAttachmentDrafts): List<QueuedConversationMessage> {
        val document = StringBuilder()
        var offset = 0
        do {
            val page = dao.textChunks(TABLE, id, FIELD, 32, offset)
            for (chunk in page) {
                check(chunk.chunkIndex == offset++) { "Queued message document is incomplete" }
                document.append(chunk.content)
            }
        } while (page.size == 32)
        if (document.isEmpty()) return emptyList()
        val encoded = JSONArray(document.toString())
        return List(encoded.length()) { index ->
            val item = encoded.getJSONObject(index)
            val value = attachments.decode(item.getJSONObject("attachments").toString())
            val sources = item.optJSONArray("sourcePluginIds")
            QueuedConversationMessage(
                item.getString("id"), item.getString("text"), value,
                item.getBoolean("interrupt"),
                sources?.let { array -> (0 until array.length()).mapNotNull { array.opt(it) as? String }.toSet() }.orEmpty(),
                readPluginRequestIds(item, "sourcePluginRequestIds"),
            )
        }
    }
}
