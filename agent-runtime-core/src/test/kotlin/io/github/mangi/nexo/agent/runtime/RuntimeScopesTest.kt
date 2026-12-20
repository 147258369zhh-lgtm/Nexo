package io.github.mangi.nexo.agent.runtime

import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import org.junit.Assert.*
import org.junit.Test

class RuntimeScopesTest {
    @Test fun cancellationIsConfinedToTheSessionAndService() {
        val app = AppScope()
        val service = app.service("test")
        val sessions = RuntimeScopes(service)
        try {
            val first = sessions.acquire("a", "1")
            val second = sessions.acquire("a", "2")
            val other = sessions.acquire("b", "1")
            assertThrows(IllegalStateException::class.java) { sessions.acquire("a", "1") }
            first.close()
            assertTrue(first.coroutineContext.job.isCompleted)
            assertTrue(second.isActive)
            sessions.cancelSession("a")
            assertFalse(second.isActive)
            assertTrue(other.isActive)
            val restarted = sessions.acquire("a", "2")
            assertTrue(restarted.isActive)
            service.cancel()
            assertFalse(other.isActive)
            assertFalse(restarted.isActive)
            assertFalse(sessions.acquire("c", "3").isActive)
            assertTrue(app.isActive)
        } finally {
            app.cancel()
        }
    }
}
