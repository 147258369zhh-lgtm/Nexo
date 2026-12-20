package io.github.mangi.nexo.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MagpieLoginLifecyclePolicyTest {
    @Test
    fun staleWebResultDoesNotMatchCurrentSession() {
        assertFalse(MagpieLoginLifecyclePolicy.matchesWebResult("session-new", "session-old"))
        assertFalse(MagpieLoginLifecyclePolicy.matchesWebResult("session-new", null))
        assertTrue(MagpieLoginLifecyclePolicy.matchesWebResult("session-new", "session-new"))
    }

    @Test
    fun stalePollResultCannotBeAppliedToAnotherActiveSession() {
        assertFalse(
            MagpieLoginLifecyclePolicy.matchesPollResult(
                activeSessionId = "session-new",
                requestedSessionId = "session-old",
                returnedSessionId = "session-old",
            ),
        )
        assertFalse(
            MagpieLoginLifecyclePolicy.matchesPollResult(
                activeSessionId = "session-new",
                requestedSessionId = "session-new",
                returnedSessionId = "session-old",
            ),
        )
    }

    @Test
    fun cancellationPropagatesAndDoesNotReturnACompletionToReconcile() = runBlocking {
        var refreshCalls = 0
        var syncCalls = 0
        var completionApplied = false
        var canceled = false

        try {
            val result = MagpieLoginLifecyclePolicy.completeLogin(
                refreshDaemon = { refreshCalls++ },
                syncModels = {
                    syncCalls++
                    throw CancellationException("screen left")
                },
            )
            completionApplied = result is MagpieLoginModelSyncResult.Success
        } catch (_: CancellationException) {
            canceled = true
        }

        assertEquals(1, refreshCalls)
        assertEquals(1, syncCalls)
        assertTrue(canceled)
        assertFalse(completionApplied)
    }

    @Test
    fun syncFailureIsReturnedAsFailureAndNeverAsSuccess() = runBlocking {
        val result = MagpieLoginLifecyclePolicy.completeLogin(
            refreshDaemon = {},
            syncModels = { error("catalog unavailable") },
        )

        assertTrue(result is MagpieLoginModelSyncResult.Failure)
        assertEquals("catalog unavailable", (result as MagpieLoginModelSyncResult.Failure).error.message)
    }
}
