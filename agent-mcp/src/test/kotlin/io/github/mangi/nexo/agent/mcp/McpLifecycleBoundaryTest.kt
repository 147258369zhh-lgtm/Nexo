package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.data.model.McpProtocolMode
import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionStage
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class McpLifecycleBoundaryTest {
    @Test fun stoppingReservesOnlyThatServerUntilCleanupFinishes() {
        val table = McpProcessTable<Any>()
        val old = table.startOrReuse("a") { Any() }
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val task = FutureTask<Boolean> {
            table.stop("a") {
                assertSame(old, it)
                entered.countDown()
                finish.await(5, TimeUnit.SECONDS)
            }
        }
        Thread(task).start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertNull(table["a"])
            assertFalse(table.stop("a") { error("double stop") })
            assertThrows(IllegalStateException::class.java) { table.startOrReuse("a") { Any() } }
            assertSame(table.startOrReuse("b") { Any() }, table["b"])
        } finally {
            finish.countDown()
        }
        assertTrue(task.get(5, TimeUnit.SECONDS))
        table.startOrReuse("a") { assertNull(it); Any() }
    }

    @Test fun failedAndThrowingStopsKeepOwnedEntryForRetry() {
        val table = McpProcessTable<Any>()
        val old = table.startOrReuse("a") { Any() }
        assertFalse(table.stop("a") { false })
        assertSame(old, table["a"])
        assertThrows(IllegalStateException::class.java) { table.stop("a") { error("interrupted") } }
        assertSame(old, table["a"])
        assertTrue(table.stop("a") { it === old })
    }

    @Test fun cancelledFirstInputCannotInvokeSecondCallbackOrSend() {
        val scope = TestScope()
        val request = JSONObject().put("method", "elicitation/create")
        val initial = JSONObject().put("resultType", "input_required")
            .put("inputRequests", JSONObject().put("a", request).put("b", request))
        var calls = 0
        val failure = assertThrows(IllegalStateException::class.java) {
            scope.withSyncScope {
                McpInputRoundTrips.complete(initial, JSONObject(), {
                    calls++
                    scope.stopped = true
                    JSONObject()
                }) { error("unexpected send") }
            }
        }
        assertSame(scope.abort, failure)
        assertEquals(1, calls)
    }

    @Test fun reverseHandlerAbortDoesNotBecomeSchemaError() {
        val scope = TestScope()
        val message = JSONObject().put("id", 1).put("method", "elicitation/create")
        val failure = assertThrows(IllegalStateException::class.java) {
            scope.withSyncScope {
                McpInputRoundTrips.reverseReply(message, {
                    scope.stopped = true
                    throw scope.abort
                }, McpProtocolMode.LEGACY)
            }
        }
        assertSame(scope.abort, failure)
    }

    private class TestScope : RunExecutionScope() {
        val abort = IllegalStateException("abort")
        var stopped = false
        override fun throwIfCancelled() { if (stopped) throw abort }
        override fun registerCancel(cancel: () -> Unit): AutoCloseable? = null
        override fun recordDeviceExecution(channel: DeviceExecutionChannel, stage: DeviceExecutionStage) = Unit
    }
}
