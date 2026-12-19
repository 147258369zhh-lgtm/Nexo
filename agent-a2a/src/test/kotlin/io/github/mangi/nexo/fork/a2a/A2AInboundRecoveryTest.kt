package io.github.mangi.nexo.fork.a2a

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class A2AInboundRecoveryTest {
    @Test fun consecutiveFailedRetriesCanRearmAndSuccessResetsBackoff() = runBlocking {
        val mutex = Mutex()
        val waits = mutableListOf<Long>()
        val recovered = CompletableDeferred<Unit>()
        val next = CompletableDeferred<Unit>()
        val recovery = A2AInboundRecovery(this, mutex, { ms ->
            if (ms == 15_000L) awaitCancellation()
            waits += ms
        }, { true })
        var scheduled = 0
        var starts = 0
        fun schedule() {
            recovery.scheduleRetryLocked({ scheduled++ }) {
                starts++
                if (starts <= 2) {
                    schedule()
                } else {
                    recovery.monitorLocked({ 1234 }, {}, { _, _, _ -> })
                    recovered.complete(Unit)
                }
            }
        }
        try {
            mutex.withLock {
                schedule()
                schedule()
            }
            withTimeout(5_000) { recovered.await() }
            assertEquals(3, starts)
            assertEquals(3, scheduled)
            assertEquals(listOf(1_000L, 2_000L, 4_000L), waits)
            mutex.withLock { recovery.scheduleRetryLocked({}) { next.complete(Unit) } }
            withTimeout(5_000) { next.await() }
            assertEquals(1_000L, waits.last())
        } finally {
            recovery.close()
        }
    }

    @Test fun stopCancelsPendingRetryAndDoesNotLoseReplacement() = runBlocking {
        val mutex = Mutex()
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val replacement = CompletableDeferred<Unit>()
        val recovery = A2AInboundRecovery(this, mutex, {
            waiting.complete(Unit)
            withContext(NonCancellable) { release.await() }
        }, { true })
        var staleStarted = false
        try {
            mutex.withLock { recovery.scheduleRetryLocked({}) { staleStarted = true } }
            withTimeout(5_000) { waiting.await() }
            mutex.withLock {
                recovery.cancelLocked()
                recovery.scheduleRetryLocked({}) { replacement.complete(Unit) }
            }
            release.complete(Unit)
            withTimeout(5_000) { replacement.await() }
            assertFalse(staleStarted)
        } finally {
            release.complete(Unit)
            recovery.close()
        }
    }

    @Test fun closedServiceCancelsRetryWhileWaitingForLifecycleLock() = runBlocking {
        val mutex = Mutex()
        val waiting = CompletableDeferred<Unit>()
        val recovery = A2AInboundRecovery(this, mutex, { waiting.complete(Unit) }, { true })
        var started = false
        try {
            mutex.withLock {
                recovery.scheduleRetryLocked({}) { started = true }
                withTimeout(5_000) { waiting.await() }
                recovery.close()
            }
            yield()
            assertFalse(started)
        } finally {
            recovery.close()
        }
    }

    @Test fun staleFailedProbeCannotRestartReplacementListener() = runBlocking {
        val mutex = Mutex()
        val probed = CompletableDeferred<Unit>()
        val replacement = CompletableDeferred<Unit>()
        var staleRestart = false
        val recovery = A2AInboundRecovery(this, mutex, {}, { port ->
            if (port == 1234) probed.complete(Unit)
            port == 5678
        })
        try {
            mutex.withLock {
                recovery.monitorLocked({ 1234 }, {}, { _, _, _ -> staleRestart = true })
                withTimeout(5_000) { probed.await() }
                recovery.cancelLocked()
                recovery.monitorLocked({ 5678 }, {}, { _, healthy, failures ->
                    assertEquals(true, healthy)
                    assertEquals(0, failures)
                    recovery.cancelLocked()
                    replacement.complete(Unit)
                })
            }
            withTimeout(5_000) { replacement.await() }
            assertFalse(staleRestart)
        } finally {
            recovery.close()
        }
    }
}
