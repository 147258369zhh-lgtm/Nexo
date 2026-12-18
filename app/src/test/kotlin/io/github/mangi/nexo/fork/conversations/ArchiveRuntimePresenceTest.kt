package io.github.mangi.nexo.fork.conversations

import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient.ActiveRunsQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ArchiveRuntimePresenceTest {
    @Test fun unavailableRuntimeCannotBeTreatedAsIdle() {
        val failure = assertThrows(IllegalStateException::class.java) {
            activeArchiveConversationIds(ActiveRunsQuery.Unavailable)
        }
        assertEquals("RUNTIME_PRESENCE_UNAVAILABLE", failure.message)
    }

    @Test fun successfulEmptyQueryAllowsScanning() {
        assertEquals(emptySet<String>(), activeArchiveConversationIds(ActiveRunsQuery.Known(emptyList())))
    }
}
