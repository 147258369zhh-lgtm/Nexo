package io.github.mangi.nexo.agent.browser

import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionStage
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserTabQueueTest {
    @Test
    fun queuedTurnsRunInSubmissionOrder() {
        val queue = BrowserTabQueue()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val order = Collections.synchronizedList(mutableListOf<Int>())
        val first = worker {
            queue.execute({}, {
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                order.add(1)
            })
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val secondQueued = CountDownLatch(1)
            val second = worker { queue.execute({ secondQueued.countDown() }, { order.add(2) }) }
            assertTrue(secondQueued.await(5, TimeUnit.SECONDS))
            val thirdQueued = CountDownLatch(1)
            val third = worker { queue.execute({ thirdQueued.countDown() }, { order.add(3) }) }
            assertTrue(thirdQueued.await(5, TimeUnit.SECONDS))
            release.countDown()
            first.get(5, TimeUnit.SECONDS)
            second.get(5, TimeUnit.SECONDS)
            third.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(1, 2, 3), order)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun cancelledWaitingTurnNeverRunsAndNextTurnCanProceed() {
        val queue = BrowserTabQueue()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = AtomicBoolean()
        val ran = AtomicBoolean()
        val first = worker { queue.execute({}, { entered.countDown(); release.await(5, TimeUnit.SECONDS) }) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val queued = CountDownLatch(1)
            val waiting = worker {
                queue.execute({
                    queued.countDown()
                    if (cancelled.get()) throw CancellationException("stopped")
                }, { ran.set(true) })
            }
            assertTrue(queued.await(5, TimeUnit.SECONDS))
            cancelled.set(true)
            try {
                waiting.get(5, TimeUnit.SECONDS)
                throw AssertionError("Expected cancellation")
            } catch (failure: ExecutionException) {
                assertTrue(failure.cause is CancellationException)
            }
            release.countDown()
            first.get(5, TimeUnit.SECONDS)
            assertEquals("next", queue.execute({}, { "next" }))
            assertFalse(ran.get())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun separateTabQueuesRunIndependently() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = worker {
            BrowserTabQueue().execute({}, { entered.countDown(); release.await(5, TimeUnit.SECONDS) })
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val second = worker { BrowserTabQueue().execute({}, { "independent" }) }
            assertEquals("independent", second.get(5, TimeUnit.SECONDS))
            assertFalse(first.isDone)
        } finally {
            release.countDown()
            first.get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun signalBeforeAwaitIsObservedImmediately() {
        val queue = BrowserTabQueue()
        val previous = queue.revision
        queue.signal()
        val checked = AtomicBoolean()
        val wait = worker { queue.awaitChange(previous, 10_000) { checked.set(true) } }
        wait.get(2, TimeUnit.SECONDS)
        assertTrue(checked.get())
        assertEquals(previous + 1, queue.revision)
    }

    @Test
    fun executionScopeFollowsTurnAndIsRestored() {
        val queue = BrowserTabQueue()
        val scope = object : RunExecutionScope() {
            override fun registerCancel(cancel: () -> Unit): AutoCloseable? = null
            override fun throwIfCancelled() = Unit
            override fun recordDeviceExecution(channel: DeviceExecutionChannel, stage: DeviceExecutionStage) = Unit
        }
        assertNull(RunExecutionScope.current())
        val caller = Thread.currentThread()
        scope.withSyncScope {
            queue.execute({}, {
                assertFalse(Thread.currentThread() === caller)
                assertSame(scope, RunExecutionScope.current())
            })
            assertSame(scope, RunExecutionScope.current())
        }
        assertNull(RunExecutionScope.current())
        queue.execute({}, { assertNull(RunExecutionScope.current()) })
    }

    private fun <T> worker(action: () -> T): FutureTask<T> =
        FutureTask(action).also { Thread(it).apply { isDaemon = true; start() } }
}
