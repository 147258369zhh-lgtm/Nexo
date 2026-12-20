package io.github.mangi.nexo.fork.tasks

import io.github.zhh_lgtm.nexo.run.TaskRuntimeReceipt
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskRuntimeSettlementTest {
    private data class Receipt(
        override val runId: String = "runtime",
        override val ok: Boolean = true,
        override val content: String = "answer",
        override val error: String? = null,
        override val failureCode: String? = null,
    ) : TaskRuntimeReceipt {
        override fun isTerminalTaskReceipt(runtimeRunId: String) = runId == runtimeRunId
    }

    private val request = AgentTaskExecutionRequest(
        "task", "runtime", "definition", AgentTaskRunKind.CHAT, "default", "prompt", "{}", "{}", 0, 1,
    )
    private var saved: TaskRuntimeReceipt? = null
    private var writeFailure: Exception? = null
    private val warnings = mutableListOf<String>()
    private val store = object : TaskReceiptStore {
        override fun save(taskRunId: String, result: TaskRuntimeReceipt) {
            assertEquals("task", taskRunId)
            writeFailure?.let { throw it }
            saved = result
        }
        override fun read(runtimeRunId: String, taskRunId: String?) = saved
    }

    private suspend fun settle(delivered: Receipt, lookup: suspend () -> TaskRuntimeReceipt? = { error("unexpected lookup") }) =
        settleTaskReceipt(request, delivered, { run, definition ->
            assertEquals("runtime", run)
            assertEquals("definition", definition)
            lookup()
        }, { store }, { warnings += it })

    @Test fun wrongDispatchUsesOnlyOwnedPersistedResult() = runBlocking {
        val owned = Receipt()
        val result = settle(Receipt("another")) { owned }
        assertSame(owned, saved)
        assertEquals(AgentTaskExecutionResult.Succeeded("runtime", "answer", "runtime"), result)
        assertTrue(store.acknowledgeTerminal("runtime") { it == "runtime" })
        assertTrue(warnings.isEmpty())
    }

    @Test fun failedWriteAndMissingResultNeverPermitAckOrReplay() = runBlocking {
        val missing = settle(Receipt("another")) { null }
        writeFailure = IOException("sensitive details")
        val failed = settle(Receipt()) as AgentTaskExecutionResult.Failed
        assertEquals(missing, failed)
        assertFalse(failed.retryable)
        assertEquals(RUNTIME_RESULT_UNCONFIRMED, failed.code)
        assertNull(failed.runtimeResultId)
        assertNull(saved)
        assertEquals(listOf("Scheduled task receipt unavailable: type=IOException"), warnings)
        var calls = 0
        val failure = runCatching { store.acknowledgeTerminal("runtime") { calls++; true } }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(0, calls)
    }

    @Test fun stoppedAndTransientFailuresKeepTheOriginalReceipt() = runBlocking {
        val stopped = Receipt(ok = false, error = "已停止", failureCode = "malformed")
        assertEquals(AgentTaskExecutionResult.Failed("RUNTIME_STOPPED", "已停止", false, "runtime"), settle(stopped))
        assertSame(stopped, saved)
        val transient = Receipt(ok = false, error = "offline", failureCode = "NETWORK_ERROR")
        assertEquals(AgentTaskExecutionResult.Failed("NETWORK_ERROR", "offline", true, "runtime"), settle(transient))
        assertSame(transient, saved)
        assertTrue(warnings.isEmpty())
    }

    @Test fun cancellationDuringPersistencePropagatesWithoutLoggingOrSettling() = runBlocking {
        writeFailure = CancellationException("worker stopped")
        assertTrue(runCatching { settle(Receipt()) }.exceptionOrNull() is CancellationException)
        assertNull(saved)
        assertTrue(warnings.isEmpty())
    }
}
