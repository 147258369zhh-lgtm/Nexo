package io.github.mangi.nexo.data.db

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Called in the DAO transaction. A blank journal means it shares the history payload. */
internal suspend fun ConversationDao.writeConversationCheckpoint(id: String, history: String?, journal: String?) {
    if (history == null && journal == null) return
    if (history != null && journal != null) {
        insertContextCheckpoints(listOf(ConversationContextCheckpointEntity(id, history, journal.takeUnless { it == history }.orEmpty())))
        return
    }
    val previous = contextCheckpointRow(id) ?: ConversationContextCheckpointEntity(id, "[]")
    if (history != null) {
        val journalReference = when {
            // Most compression makes history shorter. Size rejects that comparison without any chunk read.
            previous.journalJson.isNotBlank() -> if (checkpointContentEquals(id, JOURNAL, previous.journalJson, history)) {
                storeText(TABLE, id, JOURNAL, "")
            } else previous.journalJson
            checkpointContentEquals(id, HISTORY, previous.historyJson, history) -> return
            previous.historyJson.startsWith(ChunkedTextDao.REFERENCE_PREFIX) -> {
                deleteTextChunks(TABLE, id, JOURNAL)
                moveTextChunks(TABLE, id, HISTORY, JOURNAL)
                previous.historyJson
            }
            else -> storeText(TABLE, id, JOURNAL, previous.historyJson)
        }
        val updatedHistory = storeText(TABLE, id, HISTORY, history)
        insertContextCheckpointRow(previous.copy(historyJson = updatedHistory, journalJson = journalReference))
    } else if (journal != null) {
        val updatedJournal = if (checkpointContentEquals(id, HISTORY, previous.historyJson, journal)) "" else journal
        insertContextCheckpointRow(previous.copy(journalJson = storeText(TABLE, id, JOURNAL, updatedJournal)))
    }
}

/** A chunk reference describes size, not content. Read equal-size candidates in bounded blocks. */
private suspend fun ConversationDao.checkpointContentEquals(id: String, field: String, stored: String, candidate: String): Boolean {
    if (!stored.startsWith(ChunkedTextDao.REFERENCE_PREFIX)) return stored == candidate
    val length = stored.substringAfterLast(':').toIntOrNull() ?: error("Invalid history payload size")
    if (length != candidate.length) return false
    val coroutine = currentCoroutineContext()
    return openTextStream(TABLE, id, field, stored).reader(Charsets.UTF_8).use { reader ->
        val buffer = CharArray(8192)
        var offset = 0
        while (true) {
            coroutine.ensureActive()
            val count = reader.read(buffer)
            if (count < 0) break
            for (i in 0 until count) {
                if (offset >= candidate.length || buffer[i] != candidate[offset++]) return@use false
            }
        }
        offset == candidate.length
    }
}

private const val TABLE = "conversation_context_checkpoints"
private const val HISTORY = "history"
private const val JOURNAL = "journal"
