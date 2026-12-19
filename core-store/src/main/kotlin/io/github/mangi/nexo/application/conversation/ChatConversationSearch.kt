package io.github.mangi.nexo.application.conversation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Combines loaded and persisted matches while keeping results scoped to the current query and snapshot. */
class ChatConversationSearch<Content : Any>(
    private val scope: CoroutineScope,
    private val currentText: () -> String,
    private val onMatchesChanged: () -> Unit,
    private val searchPersisted: suspend (String) -> Set<String>,
    private val searchLoaded: suspend (String, Map<String, Content>) -> Set<String>,
    private val onPersistedError: (Exception) -> Unit,
) {
    private class Query<Content>(val text: String) {
        var snapshot: Map<String, Content>? = null
        var persistedMatches = emptySet<String>()
        var loadedMatches = emptySet<String>()
    }

    private var query = Query<Content>("")
    private var persistedJob: Job? = null
    private var loadedJob: Job? = null

    fun submit(text: String, snapshot: Map<String, Content>) {
        val normalized = text.trim()
        if (normalized == query.text) return
        val next = reset(normalized)
        onMatchesChanged()
        if (normalized.isEmpty()) return
        refreshLoaded(snapshot)
        persistedJob = scope.launch {
            delay(200)
            try {
                val matches = searchPersisted(normalized)
                if (isCurrent(next)) {
                    next.persistedMatches = matches
                    onMatchesChanged()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onPersistedError(failure)
            }
        }
    }

    fun refreshLoaded(snapshot: Map<String, Content>) {
        val active = query
        if (active.text.isEmpty() || !isCurrent(active) || active.snapshot === snapshot) return
        active.snapshot = snapshot
        loadedJob?.cancel()
        loadedJob = scope.launch {
            delay(120)
            val matches = searchLoaded(active.text, snapshot)
            if (active.snapshot === snapshot && isCurrent(active)) {
                active.loadedMatches = matches
                onMatchesChanged()
            }
        }
    }

    fun clear() {
        reset("")
    }

    fun <Row> filter(rows: List<Row>, id: (Row) -> String, title: (Row) -> String, preview: (Row) -> String): List<Row> {
        val term = currentText().trim()
        if (term.isEmpty()) return rows
        val current = query
        return rows.filter { row ->
            title(row).contains(term, ignoreCase = true) || preview(row).contains(term, ignoreCase = true) ||
                (current.text == term && (id(row) in current.persistedMatches || id(row) in current.loadedMatches))
        }
    }

    private fun isCurrent(candidate: Query<Content>): Boolean = query === candidate && currentText().trim() == candidate.text

    private fun reset(term: String): Query<Content> {
        persistedJob?.cancel()
        loadedJob?.cancel()
        return Query<Content>(term).also { query = it }
    }
}
