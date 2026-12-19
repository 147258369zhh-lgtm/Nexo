package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.run.DeviceExecutionStage
import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionTrace
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.*

class RuntimeInvocationScopeTest {
    @Test fun inheritedLocalOnlyPolicyStopsNestedWorkOnceAndUnregistersClosedObservers() {
        val parent = testRunController()
        val child = testRunController(parent)
        var stops = 0
        RuntimeInvocationScope.withController(child) {
            val scope = requireNotNull(io.github.zhh_lgtm.nexo.run.RunExecutionScope.current())
            assertFalse(scope.isOnDeviceOnly)
            requireNotNull(scope.onDeviceProcessingRequired { stops += 10 }).close()
            requireNotNull(scope.onDeviceProcessingRequired { stops++ }).use {
                parent.requireOnDeviceProcessing()
                assertTrue(scope.isOnDeviceOnly)
                child.requireOnDeviceProcessing()
                assertEquals(1, stops)
            }
            requireNotNull(scope.onDeviceProcessingRequired { stops++ }).close()
            assertEquals(2, stops)
        }
        assertFalse(parent.isCancelled)
        assertFalse(child.isCancelled)
    }

    @Test fun sharedScopeCancelsOnlyItsOwnResourcesAndRestoresAfterDispatch() {
        val owner = testRunController()
        val child = io.github.zhh_lgtm.nexo.run.RunResourceScope { AgentRunCancelledException() }
        val calls = java.util.concurrent.atomic.AtomicInteger()
        RuntimeInvocationScope.withController(owner) {
            val outer = io.github.zhh_lgtm.nexo.run.RunExecutionScope.current()
            RuntimeInvocationScope.withResources(child) {
                runBlocking(RuntimeInvocationScope.coroutineContext()) {
                    withContext(Dispatchers.IO) {
                        val current = requireNotNull(io.github.zhh_lgtm.nexo.run.RunExecutionScope.current())
                        requireNotNull(current.registerCancel { calls.incrementAndGet() }).use {
                            child.close()
                            assertThrows(AgentRunCancelledException::class.java) { current.throwIfCancelled() }
                        }
                    }
                }
            }
            assertSame(outer, io.github.zhh_lgtm.nexo.run.RunExecutionScope.current())
            owner.throwIfCancelled()
            owner.cancel()
        }
        assertEquals(1, calls.get())
        assertNull(io.github.zhh_lgtm.nexo.run.RunExecutionScope.current())
    }

    @Test fun deviceObservationsFollowDispatcherHopsAndStayInTheirOwnToolScope() {
        val outer = DeviceExecutionTrace()
        val nested = DeviceExecutionTrace()
        val entered = DeviceExecutionTrace.Observation(DeviceExecutionChannel.ACCESSIBILITY, DeviceExecutionStage.SERVICE_ENTERED)
        val started = DeviceExecutionTrace.Observation(DeviceExecutionChannel.ROOT, DeviceExecutionStage.PROCESS_STARTED)
        val verified = DeviceExecutionTrace.Observation(DeviceExecutionChannel.ROOT, DeviceExecutionStage.ROOT_VERIFIED)
        fun record(value: DeviceExecutionTrace.Observation) =
            io.github.zhh_lgtm.nexo.run.RunExecutionScope.current()?.recordDeviceExecution(value.channel, value.stage)
        RuntimeInvocationScope.withDeviceExecutionTrace(outer) {
            record(entered)
            runBlocking(RuntimeInvocationScope.coroutineContext()) {
                withContext(Dispatchers.IO) {
                    assertThrows(IllegalStateException::class.java) {
                        RuntimeInvocationScope.withDeviceExecutionTrace(nested) {
                            record(started)
                            error("fixture")
                        }
                    }
                    record(started)
                    record(verified)
                    record(verified)
                }
            }
        }
        record(DeviceExecutionTrace.Observation(DeviceExecutionChannel.ROOT, DeviceExecutionStage.REPLY_RECEIVED))
        assertEquals(listOf(entered, started, verified), outer.snapshot())
        assertEquals(listOf(started), nested.snapshot())
    }

    @Test fun suspendingToolRestoresItsOwnerAcrossDispatcherHops() {
        val controller = testRunController()
        RuntimeInvocationScope.withController(controller) {
            runBlocking(RuntimeInvocationScope.coroutineContext()) {
                withContext(Dispatchers.IO) {
                    yield()
                    assertSame(controller, RuntimeInvocationScope.controller)
                    withContext(Dispatchers.Default) {
                        delay(1)
                        assertSame(controller, RuntimeInvocationScope.controller)
                    }
                    assertSame(controller, RuntimeInvocationScope.controller)
                }
                assertSame(controller, RuntimeInvocationScope.controller)
            }
        }
        assertNull(RuntimeInvocationScope.controller)
    }

    @Test fun nestedScopeRestoresParentAndExceptionalReturnReleasesTheThread() {
        val parent=testRunController();val child=testRunController()
        assertNull(RuntimeInvocationScope.controller)
        RuntimeInvocationScope.withController(parent) {
            assertSame(parent,RuntimeInvocationScope.controller)
            assertThrows(IllegalStateException::class.java) { RuntimeInvocationScope.withController(child) {
                assertSame(child,RuntimeInvocationScope.controller);error("fixture")
            } }
            assertSame(parent,RuntimeInvocationScope.controller)
        }
        assertNull(RuntimeInvocationScope.controller)
    }

    @Test fun concurrentChildThreadsCannotBorrowAnotherRunsController() {
        val entered=CountDownLatch(2)
        val failure=AtomicReference<Throwable>()
        val workers=(1..2).map { thread {
            try {
                val owner=testRunController()
                RuntimeInvocationScope.withController(owner) {
                    entered.countDown();assertTrue(entered.await(2,TimeUnit.SECONDS))
                    assertSame(owner,RuntimeInvocationScope.controller)
                }
                assertNull(RuntimeInvocationScope.controller)
            } catch(e:Throwable) { failure.set(e) }
        } }
        workers.forEach { it.join(3_000);assertFalse(it.isAlive) }
        assertNull(failure.get())
    }
}
