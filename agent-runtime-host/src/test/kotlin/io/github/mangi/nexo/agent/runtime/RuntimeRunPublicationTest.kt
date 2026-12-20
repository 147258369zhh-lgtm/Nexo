package io.github.mangi.nexo.agent.runtime

import android.app.Application
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.AgentModelExecutionException
import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RuntimeRunPublicationTest {
    private val order = mutableListOf<String>()
    private val archived = mutableListOf<AgentEvent>()
    private val request = AgentRuntimeWire.RunRequest(
        runId = "raw", prompt = "text", images = emptyList(),
        config = ModelConfig(baseUrl = "https://example.invalid", apiKey = "", model = "test", systemPrompt = ""),
    )
    private val primary = RunId("run-current")
    private val origin = RunId("run-before")
    private val session = AgentRuntimeSession(
        request.runId, testRunController(), eventSink = { order += "session" },
        resultSink = { order += "result" }, approvalSuspensionRecorder = { _, _, _ -> order += "pending" },
    )
    private val events = object : RuntimeRunEvents {
        override fun onAgentEvent(runId: RunId, event: AgentEvent) {
            order += "event:${runId.value}:${archived.size}"
        }

        override fun onApprovalSuspended(runId: RunId, request: PendingApprovalRequest) {
            order += "approval:${runId.value}:${request.approvalId}"
        }

        override fun onLiveEvent(runId: RunId, state: RunState, eventType: RunEventType, payloadJson: String) {
            val resumed = JSONObject(payloadJson).optString("resumed_run_id")
            order += "${runId.value}:$state:$eventType:$resumed"
        }
    }
    private val publication = RuntimeRunPublication<String>(
        gateway = { events },
        journal = { order += "journal"; error("journal unavailable") },
        workflow = { order += "workflow"; error("workflow unavailable") },
        archive = AgentRunArchiveStore,
        logger = AndroidAgentLogger,
        warnThrottled = { key, _ -> order += key },
        onAcceptedEvent = { _, guard ->
            order += "project:$guard"
            if (guard == "throw") error("projection unavailable")
        },
        snapshotRequest = { order += "snapshot"; it.copy(prompt = "snapshot") },
        persistArtifacts = { snapshot, result, buffer ->
            order += "persist:${snapshot.prompt}:${result.ok}:${buffer.size}"
        },
        clearOtp = { order += "otp:$it" },
        clearGrants = { order += "grant:$it" },
    )

    @Test fun acceptedEventsAreArchivedBeforeFanOutAndProjectionFailureIsIsolated() {
        val event = AgentEvent.RunFailed("interrupted")
        publication.acceptEvent(session, event, archived, "throw", null, primary, origin)
        assertEquals(listOf(event), archived)
        assertEquals(
            listOf("session", "event:run-current:1", "event:run-before:1", "project:throw", "runtime_event_projection_failed"),
            order,
        )
        order.clear()
        publication.acceptEvent(session, AgentEvent.SearchSuggestions(1, 0, "<div>text</div>"), archived, null, null)
        assertEquals(listOf(event), archived)
        assertEquals(listOf("session", "project:null"), order)
        assertTrue(session.complete(AgentRuntimeWire.RunResult("raw", true, "done")))
        order.clear()
        publication.acceptEvent(session, event, archived, "late", null, primary, origin)
        assertEquals(listOf(event), archived)
        assertTrue(order.isEmpty())
    }

    @Test fun originDoesNotEchoTheSameRun() {
        assertNull(publication.originId(" ", primary))
        assertNull(publication.originId(primary.value, primary))
        assertEquals(origin, publication.originId(origin.value, primary))
        assertEquals(NexoRunMapper.canonicalRunId("legacy"), publication.originId("legacy", primary))
    }

    @Test fun approvalSuspendsBothRunsWithoutTerminalCleanupEvenIfLinkedJournalFails() = runBlocking {
        val pending = PendingApprovalRequest("ticket", primary, "send", "user", "high", "{}", createdAtMs = 1, expiresAtMs = 2)
        val suspended = session.suspendForApproval(pending)
        order.clear()
        val outcome = publication.suspended(primary, origin, pending, suspended, "guard")
        assertTrue(outcome.suspendedForApproval)
        assertFalse(outcome.shouldUpdateHost)
        assertSame(suspended, outcome.result)
        assertEquals("guard", outcome.entrySurfaceGuard)
        assertEquals(listOf("approval:run-current:ticket", "approval:run-before:ticket", "journal"), order)
    }

    @Test fun pauseTakesPrecedenceOverModelCodeWithoutLosingFailureContext() {
        val pause = AgentRuntimeWire.RunPause(AgentRuntimeWire.RunPause.KIND_AUTH_REQUIRED)
        session.controller.abort(AgentRunPauseException(pause))
        val failure = AgentModelExecutionException(
            AgentModelFailure("MODEL_FAILURE", false, "message"), "reasoning", emptyList(),
            AgentContextSnapshot(operationId = "old", messages = emptyList(), coveredUserTurns = 2),
        )
        val result = publication.failed(session, request, failure, false, "model", "scope", archived, null, null)
        assertFalse(result.ok)
        assertEquals("A2A_AUTH_REQUIRED", result.failureCode)
        assertSame(pause, result.pause)
        assertEquals("reasoning", result.reasoningContent)
        assertEquals("raw", result.contextSnapshot?.operationId)
        assertEquals(2, result.contextSnapshot?.coveredUserTurns)
        assertTrue(order.contains("workflow"))
        assertEquals(AgentEvent.RunFailed(checkNotNull(result.error)), archived.single())
    }

    @Test fun alreadyCancelledSessionArchivesOnceWithoutEmittingFailure() = runBlocking {
        assertTrue(session.cancel("cancel"))
        order.clear()
        val result = publication.failed(session, request, AgentRunCancelledException(), true, "model", null, archived, null, null)
        assertTrue(order.isEmpty())
        assertTrue(archived.isEmpty())
        val outcome = publication.settle(session, request, primary, null, result, null, true, archived, null, null)
        assertTrue(outcome.shouldUpdateHost)
        assertNull(outcome.completedRequest)
        assertEquals(
            listOf(
                "snapshot", "persist:snapshot:false:0", "otp:raw", "otp:run-current", "grant:raw", "grant:run-current",
                "run-current:CANCELLED:RUN_CANCELLED:",
            ), order,
        )
    }

    @Test fun completionPublishesPrimaryThenLinkedRunAfterPersistenceAndRevocation() = runBlocking {
        archived += AgentEvent.RunFailed("earlier attempt")
        val result = AgentRuntimeWire.RunResult("raw", true, "done")
        val outcome = publication.settle(session, request, primary, origin, result, null, false, archived, null, "guard")
        assertTrue(outcome.shouldUpdateHost)
        assertEquals("snapshot", outcome.completedRequest?.prompt)
        assertEquals(
            listOf(
                "snapshot", "persist:snapshot:true:1", "result", "otp:raw", "otp:run-current", "grant:raw", "grant:run-current",
                "run-current:SUCCEEDED:RUN_SUCCEEDED:", "journal", "run-before:SUCCEEDED:RUN_SUCCEEDED:run-current",
            ), order,
        )
    }
}
