package io.github.mangi.nexo.application.conversation

import android.util.JsonReader
import android.util.JsonToken
import io.github.mangi.nexo.data.db.ConversationDao
import io.github.mangi.nexo.data.db.ConversationIndexRow
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.db.openTextStream
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

const val MESSAGE_LOAD_PAGE_SIZE = 128

data class ConversationBranchLink(
    val conversationId: String,
    val familyId: String,
    val parentConversationId: String?,
)

fun ConversationDao.observeBranchLinks(): Flow<List<ConversationBranchLink>> =
    branchesFlow().map { branches ->
        branches.map { branch ->
            ConversationBranchLink(
                conversationId = branch.conversationId,
                familyId = branch.familyId,
                parentConversationId = branch.parentConversationId,
            )
        }
    }

fun ConversationDao.observeBranchGraph() =
    combine(branchesFlow(), conversationIdentitiesFlow(), branchSetupsFlow(), ::Triple)

/** Stream character metadata in bounded batches without decoding roleplay history or full messages. */
suspend fun ConversationDao.forEachConversationPreview(
    conversations: List<ConversationIndexRow>,
    consume: (ConversationIndexRow, ConversationMessageEntity?, Pair<String?, String?>?) -> Unit,
) {
    for (batch in conversations.chunked(32)) {
        val roleplayIds = batch.filter { it.hasRoleplay }.map { it.id }
        val characters = if (roleplayIds.isEmpty()) emptyMap() else roleplayRows(roleplayIds).associate { it.id to it.roleplayJson }
        batch.forEach { conversation ->
            val character = characters[conversation.id]?.let { loadCharacterSummary(this, conversation.id, it) }
            val preview = conversation.messageId?.let { messageId ->
                ConversationMessageEntity(
                    id = messageId, conversationId = conversation.id, sortIndex = 0,
                    type = conversation.messageType.orEmpty(), content = conversation.messagePreview.orEmpty(),
                    toolName = conversation.toolName,
                )
            }
            consume(conversation, preview, character)
        }
    }
}

private fun loadCharacterSummary(dao: ConversationDao, conversationId: String, stored: String): Pair<String?, String?>? {
    if (stored.isBlank()) return null
    return dao.openTextStream("conversations", conversationId, "roleplay", stored).use { stream ->
        JsonReader(stream.reader(Charsets.UTF_8)).use { reader ->
            var name: String? = null
            var avatarPath: String? = null
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "characterName" -> name = reader.nextString()
                    "avatarPath" -> if (reader.peek() == JsonToken.NULL) reader.nextNull() else avatarPath = reader.nextString()
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            check(reader.peek() == JsonToken.END_DOCUMENT) { "Invalid roleplay payload trailing data" }
            name to avatarPath
        }
    }
}

/** Call inside a read transaction. Decode rich content only after the snapshot is complete. */
suspend fun ConversationDao.questionWindowRows(
    conversationId: String, messageId: String, page: Int,
): List<ConversationMessageEntity> {
    val target = questionSortIndex(conversationId, messageId) ?: return emptyList()
    return messageRowsAfter(
        conversationId, target, MESSAGE_LOAD_PAGE_SIZE + 1,
        offset = page.coerceIn(0, 100_000) * MESSAGE_LOAD_PAGE_SIZE,
    ).map { restoreMessage(it) }
}

suspend fun ConversationDao.roleplayMessageContents(conversationId: String, ids: Set<String>): Map<String, String> =
    buildMap {
        for (page in ids.chunked(MESSAGE_LOAD_PAGE_SIZE)) {
            this@roleplayMessageContents.messageContents(conversationId, page).forEach { row ->
                put(row.id, this@roleplayMessageContents.restoreText("conversation_messages", row.id, "content", row.content))
            }
        }
    }

suspend fun <M : Any> ConversationDao.readTranscript(
    conversationId: String,
    decode: (ConversationMessageEntity) -> M?,
): List<M> = buildList {
    var offset = 0
    while (true) {
        val page = this@readTranscript.messagesPage(conversationId, MESSAGE_LOAD_PAGE_SIZE, offset)
        page.mapNotNullTo(this, decode)
        if (page.size < MESSAGE_LOAD_PAGE_SIZE) break
        offset += page.size
    }
}
