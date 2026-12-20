package io.github.zhh_lgtm.nexo.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RunSettlementTest {
    private data class Result(val detail: String, val ok: Boolean)
    private val attempted = Result("worker", true)

    private class Fixture {
        val events = mutableListOf<String>()
        var terminal: Result? = null
        var terminalVisible = false
        var sealFailure = false
        var persistFailure = false
        var archiveFailure = false
        var complete: (Result, (Result) -> Unit) -> Boolean = { result, beforePublish ->
            beforePublish(result)
            terminal = result
            terminalVisible = true
            events += "published:${result.detail}"
            true
        }

        fun settle(surface: RunSettlement.Surface, result: Result, cancelled: Boolean = false, response: String? = "answer") =
            RunSettlement.settle(
                surface = surface,
                result = result,
                response = response,
                isTerminal = { events += "terminal?"; terminalVisible },
                terminalResult = { terminal },
                succeeded = Result::ok,
                snapshotRequest = { events += "snapshot"; "request" },
                complete = { attempted, beforePublish -> events += "claim"; complete(attempted, beforePublish) },
                persist = { request, published ->
                    events += "persist:$request:${published.detail}"
                    if (persistFailure) error("unavailable archive")
                },
                onPersistFailure = { events += "persist failed" },
                sealCheckpoint = { events += "seal"; if (sealFailure) error("unavailable checkpoint") },
                onSealFailure = { events += "seal failed" },
                cancelled = cancelled,
                archiveCancelled = { result ->
                    events += "archive cancelled:${result.detail}"
                    if (archiveFailure) error("unavailable archive")
                },
                onCancelArchiveFailure = { events += "cancel archive failed" },
            )
    }

    @Test fun cancellationFromCheckpointIsPropagated() {
        val fixture = Fixture()
        fixture.complete = { result, beforePublish ->
            beforePublish(result)
            true
        }
        val cancellation = kotlinx.coroutines.CancellationException("stopped")
        org.junit.Assert.assertSame(cancellation, org.junit.Assert.assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            RunSettlement.settle<Result, String, String>(
                surface = RunSettlement.Surface.CONVERSATION, result = attempted, response = null,
                isTerminal = { false }, terminalResult = { null }, succeeded = Result::ok,
                snapshotRequest = { "request" }, complete = fixture.complete,
                persist = { _, _ -> }, onPersistFailure = {},
                sealCheckpoint = { throw cancellation }, onSealFailure = { error("must propagate") },
            )
        })
    }

    @Test fun winnerSealsAndPersistsBeforeTheSessionPublishes() {
        val fixture = Fixture().apply { sealFailure = true }
        val result = fixture.settle(RunSettlement.Surface.CONVERSATION, attempted)
        assertEquals(listOf("snapshot", "claim", "seal", "seal failed", "persist:request:worker", "published:worker"),
            fixture.events)
        assertEquals(RunSettlement.Outcome(attempted, "request", "answer", true), result)
    }

    @Test fun replacementTerminalIsPersistedAndFailureSuppressesTheModelResponse() {
        val published = Result("ledger failure", false)
        val fixture = Fixture().apply {
            persistFailure = true
            complete = { _, beforePublish ->
                beforePublish(published)
                terminal = published
                events += "published:${published.detail}"
                true
            }
        }
        val result = fixture.settle(RunSettlement.Surface.AUXILIARY, attempted)
        assertEquals(listOf("terminal?", "snapshot", "claim", "seal", "persist:request:ledger failure", "persist failed",
            "published:ledger failure"), fixture.events)
        assertEquals(published, result.result)
        assertEquals("request", result.completedRequest)
        assertNull(result.response)
        assertFalse(result.shouldUpdateHost)
    }

    @Test fun alreadyTerminalConversationCancellationArchivesTheWorkerResultWithoutAnotherClaim() {
        val cancelled = Result("cancelled worker", false)
        val fixture = Fixture().apply {
            terminal = Result("already published", false)
            terminalVisible = true
            archiveFailure = true
        }
        val result = fixture.settle(RunSettlement.Surface.CONVERSATION, cancelled, cancelled = true)
        assertEquals(listOf("terminal?", "archive cancelled:cancelled worker", "cancel archive failed"), fixture.events)
        assertEquals(cancelled, result.result)
        assertNull(result.completedRequest)
        assertNull(result.response)
        assertTrue(result.shouldUpdateHost)
    }

    @Test fun alreadyTerminalAuxiliarySkipsSnapshotAndReturnsTheExistingResult() {
        val existing = Result("already published", true)
        val fixture = Fixture().apply { terminal = existing; terminalVisible = true }
        val result = fixture.settle(RunSettlement.Surface.AUXILIARY, attempted)
        assertEquals(listOf("terminal?"), fixture.events)
        assertEquals(RunSettlement.Outcome<Result, String, String>(existing), result)
    }

    @Test fun losingClaimNeverSealsPersistsOrReturnsAnUncommittedResponse() {
        val existing = Result("won the race", true)
        for (surface in RunSettlement.Surface.entries) {
            val fixture = Fixture().apply {
                complete = { _, _ -> terminal = existing; false }
            }
            val result = fixture.settle(surface, attempted)
            assertEquals(RunSettlement.Outcome<Result, String, String>(existing), result)
            val expected = if (surface == RunSettlement.Surface.AUXILIARY) listOf("terminal?", "snapshot", "claim")
                else listOf("snapshot", "claim")
            assertEquals(expected, fixture.events)
        }
    }
}
