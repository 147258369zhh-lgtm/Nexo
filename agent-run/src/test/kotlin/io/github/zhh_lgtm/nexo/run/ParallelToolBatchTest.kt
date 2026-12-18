package io.github.zhh_lgtm.nexo.run

import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ParallelToolBatchTest {
    @Test
    fun laterCallCanFinishFirstWhileSettledReceiptsStayInModelOrder() = runBlocking {
        val laterFinished = CompletableDeferred<Unit>()
        val finished = CopyOnWriteArrayList<String>()
        val settled = mutableListOf<String>()
        val calls = listOf("first", "second")
        val returned = ParallelToolBatch.execute(
            calls,
            onFinished = { value ->
                finished += value
                if (value == "second") laterFinished.complete(Unit)
            },
            onSettled = { settled += it },
        ) { value ->
            if (value == "first") withTimeout(5_000L) { laterFinished.await() }
            value
        }
        assertEquals(calls.reversed(), finished)
        assertEquals(calls, returned)
        assertEquals(calls, settled)
    }

    @Test
    fun aFailedFinishEventRetainsAnAlreadyExecutedCall() {
        val finished = CompletableDeferred<Unit>()
        val settled = mutableListOf<String>()
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                ParallelToolBatch.execute(
                    listOf("first", "second"),
                    onFinished = { value ->
                        if (value == "first") error("event sink failed")
                        finished.complete(Unit)
                    },
                    onSettled = { settled += it },
                ) { value ->
                    if (value == "first") withTimeout(5_000L) { finished.await() }
                    value
                }
            }
        }
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it.message == "event sink failed" })
        assertEquals(listOf("first", "second"), settled)
    }

    @Test
    fun settlementFailureDoesNotReplaceApprovalOrLoseAnotherCompletedReceipt() {
        val bothDone = CompletableDeferred<Unit>()
        val finished = CopyOnWriteArrayList<String>()
        val settled = mutableListOf<String>()
        val approval = PendingApprovalRequest(
            approvalId = "a1", runId = RunId("r1"), toolName = "third",
            origin = "local_chat", riskClass = "WRITE", summaryJson = "{}",
            createdAtMs = 1L, expiresAtMs = 60_000L,
        )
        val failure = assertThrows(RunSuspendedForApprovalException::class.java) {
            runBlocking {
                ParallelToolBatch.execute(
                    listOf("first", "second", "third"),
                    onFinished = {
                        finished += it
                        if (finished.size == 2) bothDone.complete(Unit)
                    },
                    onSettled = {
                        settled += it
                        if (it == "first") error("publication failed")
                    },
                ) { call ->
                    if (call == "third") {
                        withTimeout(5_000L) { bothDone.await() }
                        throw RunSuspendedForApprovalException(approval)
                    }
                    call
                }
            }
        }
        assertEquals(approval, failure.request)
        assertEquals(listOf("first", "second"), settled)
        assertTrue(failure.suppressed.any { it.message == "publication failed" })
    }

    @Test
    fun firstSettlementFailurePropagatesAfterAllCompletedCallsWereOffered() {
        val settled = mutableListOf<String>()
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                ParallelToolBatch.execute(listOf("a", "b"), {}, {
                    settled += it
                    error(it)
                }) { it }
            }
        }
        assertEquals(listOf("a", "b"), settled)
        assertEquals("a", failure.message)
        assertEquals("b", failure.suppressed.single().message)
    }
}
