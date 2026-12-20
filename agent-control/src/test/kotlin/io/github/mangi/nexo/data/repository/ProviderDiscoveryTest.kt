package io.github.mangi.nexo.data.repository

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ProviderDiscoveryTest {
    @Test fun replacementAndRemovalCancelOnlyTheMatchingProvider() = runBlocking {
        val owner = ProviderDiscovery(this)
        val started = mutableListOf<String>()
        val stopped = mutableListOf<String>()
        fun start(key: String, label: String) = owner.schedule(key) {
            started += label
            try {
                awaitCancellation()
            } finally {
                stopped += label
            }
        }
        start("a", "old")
        start("b", "other")
        yield()
        start("a", "new")
        yield()
        assertEquals(listOf("old", "other", "new"), started)
        assertEquals(listOf("old"), stopped)
        owner.cancelDiscovery("a")
        yield()
        assertEquals(listOf("old", "new"), stopped)
        owner.cancelDiscovery("b")
        yield()
        assertEquals(listOf("old", "new", "other"), stopped)
    }
}
