package io.github.mangi.nexo.agent.runtime

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRunPauseInterruptTest {
    @Test
    fun interruptingPausedWorkerWakesSuspendedSiblingAndCancelsResourcesOnce() = runBlocking {
        val controller = AgentRunController()
        controller.pause()
        val cancelled = AtomicInteger()
        val resource = controller.register { cancelled.incrementAndGet() }
        val sibling = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { controller.awaitIfPaused() }.exceptionOrNull()
        }
        val failure = AtomicReference<Throwable>()
        val interrupted = AtomicBoolean()
        val worker = thread(isDaemon = true) {
            failure.set(runCatching { controller.throwIfCancelled() }.exceptionOrNull())
            interrupted.set(Thread.currentThread().isInterrupted)
        }
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (worker.state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.yield()
            assertEquals(Thread.State.WAITING, worker.state)
            worker.interrupt()
            worker.join(2_000)
            assertFalse(worker.isAlive)
            assertTrue(failure.get() is AgentRunCancelledException)
            assertTrue(interrupted.get())
            assertTrue(withTimeout(2_000) { sibling.await() } is AgentRunCancelledException)
            assertFalse(controller.isPaused)
            assertEquals(1, cancelled.get())
            controller.cancel()
            assertEquals(1, cancelled.get())
        } finally {
            controller.cancel()
            resource.close()
            worker.join(2_000)
        }
    }
}
