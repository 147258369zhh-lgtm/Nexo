package io.github.zhh_lgtm.nexo.run

import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class RunToolExecutionTest {
    private class Host : RunToolExecution.Host<String, String> {
        val started = mutableListOf<String>()
        val completed = CopyOnWriteArrayList<String>()
        val queued = CompletableDeferred<Int>()
        var pauses = 0
        var admissions = 0
        override var cancelled = false
        var execute: suspend (String) -> String = { it }
        override suspend fun awaitIfPaused() { pauses++ }
        override fun checkActive() { if (cancelled) throw CancellationException("stopped") }
        override fun started(call: String) { started += call }
        override fun queued(call: String, limit: Int, position: Int) { queued.complete(limit) }
        override fun admitted(call: String, waitedMillis: Long) { admissions++ }
        override suspend fun invoke(call: String) = execute(call)
        override fun failed(call: String, failure: Exception) = "error:$call"
        override fun cancelled(call: String, subagent: Boolean) = "cancel:$call"
        override fun finished(receipt: String) { completed += receipt }
    }

    private val host = Host()
    private val round = RunModelRound()
    private val budget = RunBudgetGuard(RunBudget(hardToolCalls = 2), { code, _ -> IllegalStateException(code) })
    private val global = SubagentConcurrencyGate(2)
    private val runner = RunToolExecution(budget, round, 1, host, global)

    @Test fun budgetRejectsWholeBatchBeforeAnyEffect() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking { runner.executeParallel(listOf("a", "b", "c"), true) {} }
        }
        assertTrue(host.started.isEmpty())
        assertFalse(round.startedLocalEffect)
        assertEquals(0, budget.toolCallsUsed())
    }

    @Test fun childrenWaitForParentPermitAndReturnGlobalPermits() = runBlocking {
        val active = AtomicInteger()
        val settled = mutableListOf<String>()
        host.execute = {
            assertEquals(1, active.incrementAndGet())
            assertEquals(1, global.availablePermits())
            assertEquals(1, withTimeout(5_000L) { host.queued.await() })
            active.decrementAndGet()
            it
        }
        val calls = listOf("a", "b")
        assertEquals(calls, runner.executeParallel(calls, true) { settled += it })
        assertEquals(calls, settled)
        assertEquals(calls, host.started)
        assertEquals(1, host.admissions)
        assertEquals(2, host.pauses)
        assertEquals(2, global.availablePermits())
        assertTrue(round.startedLocalEffect)
    }

    @Test fun cancellationPropagatesAcrossBothGatesAndReleasesPermits() {
        host.execute = { throw CancellationException("stop") }
        assertThrows(CancellationException::class.java) {
            runBlocking { runner.executeParallel(listOf("a", "b"), true) {} }
        }
        assertTrue(host.completed.isEmpty())
        assertEquals(2, global.availablePermits())
        assertEquals(0, global.waitingCount())
    }

    @Test fun stopSignalsAndInterruptionsAreNeverConvertedToToolReceipts() {
        class Stop : RuntimeException(), RunStopSignal
        host.execute = { throw Stop() }
        assertThrows(Stop::class.java) {
            runBlocking { runner.executeParallel(listOf("a"), true) { fail("unexpected receipt") } }
        }
        host.execute = { throw InterruptedException() }
        assertThrows(InterruptedException::class.java) {
            runBlocking { runner.executeParallel(listOf("b"), false) { fail("unexpected receipt") } }
        }
        assertTrue(host.completed.isEmpty())
    }

    @Test fun readerFailureOrCancelledInputNeverAcquiresChildPermits() = runBlocking {
        host.execute = {
            assertEquals(2, global.availablePermits())
            error("offline")
        }
        assertEquals(listOf("error:a"), runner.executeParallel(listOf("a"), false) {})
        host.cancelled = true
        host.execute = { fail("must not execute").toString() }
        assertEquals(listOf("cancel:b"), runner.executeParallel(listOf("b"), false) {})
        assertFalse(round.startedLocalEffect)
    }
}
