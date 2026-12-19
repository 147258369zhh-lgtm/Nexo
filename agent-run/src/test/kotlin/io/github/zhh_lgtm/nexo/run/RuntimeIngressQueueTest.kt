package io.github.zhh_lgtm.nexo.run

import kotlinx.coroutines.async
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeIngressQueueTest {
    @Test fun admissionIsAcknowledgedOnlyAfterExecutionAndQueuedShutdownResolvesFalse() = kotlinx.coroutines.runBlocking {
        val executor = ManualExecutor()
        val queue = RuntimeIngressQueue(executor)
        val first = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { queue.awaitAdmission { true } }
        assertFalse(first.isCompleted)
        executor.all().single().run()
        assertTrue(first.await())
        val second = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            queue.awaitAdmission { error("stopped request was admitted") }
        }
        queue.shutdown()
        assertFalse(second.await())
        assertFalse(queue.awaitAdmission { error("after shutdown") })
    }

    @Test fun oneIngressQueuePreservesOrderAndTransfersRequestOwnershipOnAdmission() {
        val executor = ManualExecutor()
        val queue = RuntimeIngressQueue(executor)
        val trace = mutableListOf<String>()
        queue.dispatch({ error("rejected") }, { error("executor rejected") }, { throw it }) { trace += "command" }
        queue.submitStart({ trace += "close" }, { error("stopped: $it") }, { throw it }) { trace += "admit" }
        assertTrue(trace.isEmpty())
        executor.all().forEach(Runnable::run)
        queue.shutdown()
        assertEquals(listOf("command", "admit"), trace)
    }

    @Test fun shutdownClosesQueuedRequestsOnceAndDistinguishesLaterRequests() {
        val executor = ManualExecutor()
        val queue = RuntimeIngressQueue(executor)
        val trace = mutableListOf<String>()
        fun submit(id: String) = queue.submitStart({ trace += "close:$id" }, { trace += "$it:$id" }, { throw it }) {
            error("stopped request was admitted")
        }
        submit("queued")
        val staleRunnable = executor.all().single()
        queue.shutdown()
        assertTrue(queue.isStopped)
        staleRunnable.run()
        submit("late")
        assertEquals(listOf("close:queued", "AFTER_ENQUEUE:queued", "close:late", "BEFORE_ENQUEUE:late"), trace)
    }

    @Test fun rejectedEnqueueReleasesRequestAndReportsStoppedAfterEnqueueAttempt() {
        val executor = ManualExecutor().apply { reject = true }
        val queue = RuntimeIngressQueue(executor)
        val trace = mutableListOf<String>()
        queue.submitStart({ trace += "close" }, { trace += it.name }, { throw it }) { error("must not run") }
        queue.shutdown()
        assertEquals(listOf("close", "AFTER_ENQUEUE"), trace)
    }

    @Test fun stoppingDuringAdmissionLeavesItToTheRunningOwnerAndDoesNotRepeatClose() {
        val executor = ManualExecutor()
        val queue = RuntimeIngressQueue(executor)
        val trace = mutableListOf<String>()
        val failure = IllegalStateException("admission failed")
        queue.submitStart({ trace += "close" }, { error("in-flight request must not be cancelled as queued") }, {
            trace += "report"
            assertSame(failure, it)
        }) {
            trace += "admit"
            queue.shutdown()
            throw failure
        }
        executor.all().forEach(Runnable::run)
        assertEquals(listOf("admit", "close", "report"), trace)
    }

    @Test fun commandsRetainDistinctExecutorRejectionStoppedAndFailurePaths() {
        val executor = ManualExecutor()
        val queue = RuntimeIngressQueue(executor)
        val trace = mutableListOf<String>()
        val operationFailure = IllegalStateException("operation failed")
        fun dispatch() = queue.dispatch({ trace += "rejected" }, { trace += "executor log" }, {
            assertSame(operationFailure, it)
            trace += "operation log"
        }) { throw operationFailure }
        dispatch()
        executor.all().forEach(Runnable::run)
        dispatch()
        val stale = executor.all().single()
        assertFalse(queue.isStopped)
        queue.shutdown()
        stale.run()
        dispatch()
        assertEquals(listOf("operation log", "rejected", "rejected", "executor log"), trace)
    }

    private class ManualExecutor : AbstractExecutorService() {
        private val tasks = ArrayDeque<Runnable>()
        private var stopped = false
        var reject = false

        fun all(): List<Runnable> = tasks.toList().also { tasks.clear() }

        override fun execute(command: Runnable) {
            if (stopped || reject) throw RejectedExecutionException()
            tasks += command
        }
        override fun shutdown() { stopped = true }
        override fun shutdownNow(): MutableList<Runnable> {
            shutdown()
            return all().toMutableList()
        }
        override fun isShutdown() = stopped
        override fun isTerminated() = stopped && tasks.isEmpty()
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = isTerminated
    }
}
