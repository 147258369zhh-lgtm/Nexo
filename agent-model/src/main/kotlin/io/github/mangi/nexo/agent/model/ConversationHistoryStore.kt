package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.db.ChunkedTextDao
import io.github.mangi.nexo.data.db.ConversationContextCheckpointEntity
import io.github.mangi.nexo.data.db.ConversationDao
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.db.openTextStream

object ConversationHistoryStore {
    suspend fun writeChanges(
        dao: ConversationDao, id: String, history: List<ConversationMessage>, journal: List<ConversationMessage>,
        oldHistory: List<ConversationMessage>?, oldJournal: List<ConversationMessage>?, onPhase: (String) -> Unit,
    ) {
        val historyChanged = oldHistory == null || history != oldHistory
        val journalChanged = oldJournal == null || journal != oldJournal
        if (!historyChanged && !journalChanged) return
        val missing = (!historyChanged || !journalChanged) && dao.contextCheckpointRow(id) == null
        onPhase("encode_history")
        val encodedHistory = if (missing || historyChanged) AgentConversationCodec.encodeConversationCheckpoint(history) else null
        onPhase("encode_journal")
        val encodedJournal = if (missing || journalChanged) {
            if (encodedHistory != null && history == journal) encodedHistory
            else AgentConversationCodec.encodeTranscriptForStorage(journal)
        } else null
        onPhase("write_checkpoint")
        dao.updateContextCheckpoint(id, encodedHistory, encodedJournal)
    }

    suspend fun load(
        dao: ConversationDao, id: String, checkpoint: ConversationContextCheckpointEntity?, pageSize: Int,
    ): Pair<List<ConversationMessage>, List<ConversationMessage>> {
        require(pageSize > 0)
        val journal = decode(dao, id, "journal", checkpoint?.journalJson)
        val history = if (checkpoint != null && checkpoint.historyJson == checkpoint.journalJson &&
            !checkpoint.historyJson.startsWith(ChunkedTextDao.REFERENCE_PREFIX)
        ) journal else decode(dao, id, "history", checkpoint?.historyJson)
        val restored = history.ifEmpty { loadLegacyHistory(dao, id, pageSize) }
        return ChatHistoryPrivacy.restoreFromJournal(restored, journal) to journal
    }

    private fun decode(dao: ConversationDao, id: String, field: String, stored: String?): List<ConversationMessage> {
        if (stored.isNullOrBlank()) return emptyList()
        return dao.openTextStream("conversation_context_checkpoints", id, field, stored).use { stream ->
            AgentConversationCodec.decodeTranscript(stream)
        }
    }

    private suspend fun loadLegacyHistory(dao: ConversationDao, id: String, pageSize: Int): List<ConversationMessage> =
        buildList {
            var offset = 0
            while (true) {
                val page = dao.legacyMessageRowsPage(id, pageSize, offset).map { dao.restoreMessage(it) }
                addAll(page.toLegacyHistory())
                if (page.size < pageSize) break
                offset += page.size
            }
        }

    private fun List<ConversationMessageEntity>.toLegacyHistory(): List<ConversationMessage> = mapNotNull { message ->
        when (message.type) {
            "user" -> ConversationMessage(role = "user", messageId = message.id, content = message.content)
            "assistant" -> message.content.takeIf { it.isNotBlank() }?.let { content ->
                ConversationMessage(role = "assistant", messageId = message.id, content = content)
            }
            else -> null
        }
    }
}
