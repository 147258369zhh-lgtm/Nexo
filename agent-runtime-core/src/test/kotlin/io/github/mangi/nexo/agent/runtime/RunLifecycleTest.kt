package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.run.RunResourceScope
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class RunLifecycleTest {
    @Test fun registrationClosedByAnEarlierCancellationCallbackDoesNotFire() {
        val run = RunLifecycle()
        var calls = 0
        lateinit var later: AutoCloseable
        run.register { later.close() }
        later = run.register { calls++ }
        run.cancel()
        assertEquals(0, calls)
        assertTrue(run.isUserCancelled)
    }

    @Test fun localAndParentInstructionChangesWakeAnApprovalOnlyOnce() {
        val parent = RunLifecycle()
        val child = RunLifecycle(parent)
        val calls = AtomicInteger()
        child.onInstructionChange { calls.incrementAndGet() }.use {
            assertTrue(parent.steer("parent"))
            assertTrue(child.steer("child"))
            assertTrue(child.delegationOutdated)
        }
        assertEquals(1, calls.get())
        child.onInstructionChange { calls.incrementAndGet() }.close()
        assertEquals(2, calls.get())
    }

    @Test fun competingOwnersCannotBothBindDifferentConversationIds() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(32) {
                val owner = RunLifecycle()
                val start = CountDownLatch(1)
                val results = listOf("a", "b").map { id ->
                    pool.submit<Boolean> {
                        check(start.await(3, TimeUnit.SECONDS))
                        try {
                            owner.bindConversationId(id)
                            true
                        } catch (_: IllegalStateException) {
                            false
                        }
                    }
                }
                start.countDown()
                assertEquals(1, results.count { it.get(3, TimeUnit.SECONDS) })
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun nested(owner: RunLifecycle, invocation: RunResourceScope) = object : RunExecutionScope() {
        override val invocationCancellation = invocation
        override fun registerCancel(cancel: () -> Unit) = owner.registerCancel(cancel)
        override fun throwIfCancelled() = owner.throwIfCancelled()
        override fun recordDeviceExecution(channel: DeviceExecutionChannel, stage: DeviceExecutionStage) = Unit
    }

    @Test fun interruptingAPausedChildDoesNotCancelTheRun() {
        val owner = RunLifecycle().apply { pause() }
        val cause = AgentRunCancelledException()
        val invocation = RunResourceScope { cause }
        val pool = Executors.newSingleThreadExecutor()
        val ready = CountDownLatch(1)
        try {
            val failure = pool.submit<Throwable?> {
                nested(owner, invocation).withSyncScope {
                    invocation.register(Thread.currentThread()::interrupt).use {
                        ready.countDown()
                        runCatching { owner.throwIfCancelled() }.exceptionOrNull()
                    }
                }
            }
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            invocation.close()
            assertSame(cause, failure.get(2, TimeUnit.SECONDS))
            assertTrue(owner.isPaused)
            assertFalse(owner.isCancelled)
            owner.resume()
            owner.throwIfCancelled()
        } finally {
            owner.cancel()
            pool.shutdownNow()
        }
    }

    @Test fun throwingInitialLocalOnlyObserverIsRemovedFromBothRuns() {
        val parent = RunLifecycle().apply { requireOnDeviceProcessing() }
        val child = RunLifecycle(parent)
        val failure = IllegalStateException("stop failed")
        assertSame(failure, runCatching { child.onDeviceProcessingRequired { throw failure } }.exceptionOrNull())
        val field = RunLifecycle::class.java.getDeclaredField("onDeviceObservers").apply { isAccessible = true }
        listOf(parent, child).forEach { assertTrue((field.get(it) as Collection<*>).isEmpty()) }
    }

    @Test fun nestedAndParentStopsShareOneCallbackAndKeepTheAbortReason() {
        val invocation = RunResourceScope { AgentRunCancelledException() }
        val owner = RunLifecycle()
        val context = nested(owner, invocation)
        val calls = AtomicInteger()
        val failure = IllegalStateException("deadline")
        context.withSyncScope {
            owner.register { calls.incrementAndGet() }
            invocation.close()
            assertThrows(AgentRunCancelledException::class.java) { owner.throwIfStopped() }
        }
        owner.throwIfStopped()
        assertFalse(owner.isCancelled)
        owner.abort(failure)
        owner.cancel()
        assertEquals(1, calls.get())
        assertSame(failure, owner.abortFailure)
        assertFalse(owner.isUserCancelled)
    }
}
