package io.github.mangi.nexo.data.repository

import androidx.room.RoomDatabase
import io.github.mangi.nexo.storage.withTransaction
import io.github.mangi.nexo.data.db.ConversationDao
import io.github.mangi.nexo.data.db.openTextStream
import java.io.Reader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException

/** 只返回命中的会话标识，搜索不把未打开会话的正文带回界面状态。 */
class ConversationSearchRepository(private val database: RoomDatabase, private val dao: ConversationDao) {
    suspend fun searchArchivedIds(query: String, ids: List<String>): Set<String> = withContext(Dispatchers.IO) {
        if (query.isBlank() || ids.isEmpty()) return@withContext emptySet()
        database.withTransaction {
            searchMessageStreams(query, ids)
        }
    }

    suspend fun search(query: String, matchingNoticeCodes: List<String>): Set<String> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptySet()
        database.withTransaction {
            // 引用与分块共享读快照；内存仅保留当前块和跨块匹配所需的后缀。
            searchMessageStreams(query) + dao.searchSystemNotices(matchingNoticeCodes)
        }
    }

    private suspend fun searchMessageStreams(query: String, ids: List<String>? = null): Set<String> {
        val matches = mutableSetOf<String>()
        val cancellation = currentCoroutineContext()
        var after = Long.MIN_VALUE
        while (true) {
            cancellation.ensureActive()
            val page = if (ids == null) dao.messageSearchPage(after)
                else dao.archiveMessageSearchPage(ids, after)
            if (page.isEmpty()) break
            for (row in page) {
                after = row.rowId
                if (row.conversationId in matches) continue
                val contentMatches = row.type in textMessageTypes &&
                    dao.openTextStream("conversation_messages", row.id, "content", row.content)
                        .reader(Charsets.UTF_8).use { it.containsText(query, cancellation::ensureActive) }
                val detailMatches = when (row.type) {
                    "tool" -> listOf(row.toolName, row.argumentsSummary, row.resultSummary)
                        .any { it?.contains(query, ignoreCase = true) == true }
                    "system_notice" -> row.resultSummary?.contains(query, ignoreCase = true) == true
                    "tool_summary" -> toolNamesMatch(row.toolsJson, query)
                    else -> false
                }
                if (contentMatches || detailMatches) matches += row.conversationId
            }
        }
        return matches
    }

    private fun toolNamesMatch(stored: String, query: String): Boolean {
        val names = try { JSONArray(stored) } catch (_: JSONException) { return false }
        return (0 until names.length()).any { names.optString(it).contains(query, ignoreCase = true) }
    }

    private fun Reader.containsText(query: String, checkCancelled: () -> Unit): Boolean {
        val buffer = CharArray(DEFAULT_BUFFER_SIZE)
        var overlap = ""
        while (true) {
            checkCancelled()
            val count = read(buffer)
            if (count < 0) return false
            val candidate = overlap + String(buffer, 0, count)
            if (candidate.contains(query, ignoreCase = true)) return true
            overlap = candidate.takeLast(query.length - 1)
        }
    }

    private val textMessageTypes = setOf("user", "assistant", "thinking", "tool")
}
