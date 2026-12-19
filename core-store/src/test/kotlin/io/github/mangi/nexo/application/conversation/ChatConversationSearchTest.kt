package io.github.mangi.nexo.application.conversation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatConversationSearchTest {
    @Test
    fun lateQueryAndReplacedSnapshotCannotPublishMatches() = runBlocking {
        val staleQuery = CompletableDeferred<Unit>()
        val staleSnapshot = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val current = CompletableDeferred<Unit>()
        var term = "first"
        val rows = listOf("old", "replaced", "loaded", "persisted")
        val updates = mutableListOf<List<String>>()
        lateinit var search: ChatConversationSearch<String>

        suspend fun lateResult(started: CompletableDeferred<Unit>, id: String) = withContext(NonCancellable) {
            started.complete(Unit)
            release.await()
            setOf(id)
        }

        withTimeout(10_000) {
            coroutineScope {
                search = ChatConversationSearch(
                    scope = this,
                    currentText = { term },
                    onMatchesChanged = {
                        val result = search.filter(rows, { it }, { "" }, { "" })
                        updates.add(result)
                        if (result == listOf("loaded", "persisted")) current.complete(Unit)
                    },
                    searchPersisted = {
                        if (it == "first") lateResult(staleQuery, "old") else setOf("persisted")
                    },
                    searchLoaded = { text, snapshot ->
                        when {
                            text == "first" -> emptySet()
                            "replaced" in snapshot -> lateResult(staleSnapshot, "replaced")
                            else -> snapshot.keys
                        }
                    },
                    onPersistedError = { throw it },
                )
                try {
                    search.submit(term, emptyMap())
                    staleQuery.await()
                    term = "second"
                    search.submit(term, mapOf("replaced" to "body"))
                    staleSnapshot.await()
                    search.refreshLoaded(mapOf("loaded" to "body"))
                    current.await()
                    updates.clear()
                } finally {
                    release.complete(Unit)
                }
            }
        }

        assertEquals(emptyList<List<String>>(), updates)
        assertEquals(listOf("loaded", "persisted"), search.filter(rows, { it }, { "" }, { "" }))
    }
}
