package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.zhh_lgtm.nexo.application.api.ReplayPolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RuntimeExecutionSessionTest {
    private val owner = RunId("owner")
    private val pending = PendingApprovalRequest(
        approvalId = "apr-fixture", runId = owner, toolName = "write_file", origin = "local",
        riskClass = "WRITE", summaryJson = "{}", createdAtMs = 100L, expiresAtMs = 200L,
    )
    private val request = AgentRuntimeWire.RunRequest(
        runId = owner.value, prompt = "prompt", images = emptyList(),
        config = ModelConfig(baseUrl = "https://example.invalid", apiKey = "", model = "fixture", systemPrompt = ""),
        handoff = AgentRuntimeWire.EntryHandoff(owner.value, AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, "chat"),
    )

    private class Session(
        run: String,
        persist: ((PendingApprovalRequest, List<ConversationMessage>, AgentContextSnapshot?) -> Unit)? = null,
    ) : RuntimeExecutionSession<RunLifecycle>(
        runId = run, controller = RunLifecycle(), replayVerdict = { ReplayPolicyEngine.decide(null, false) },
        approvalSuspensionRecorder = persist,
    )

    private class Handle(request: AgentRuntimeWire.RunRequest) :
        RuntimeRunHandle<Session>(request, Session(request.runId), null, {})

    @Test fun stoppedScopeClosesBindingWithoutRunningTheClaim() {
        val parent = kotlinx.coroutines.Job().apply { cancel() }
        val handle = Handle(request)
        var closed = 0
        val started = kotlinx.coroutines.CoroutineScope(parent).launchClaimedRun(
            handle, AutoCloseable { closed++ },
        ) { fail("A stopped scope cannot execute the claim") }
        assertFalse(started)
        assertTrue(handle.session.isTerminal)
        assertEquals(1, closed)
    }

    @Test fun claimedRunWithoutTerminalResultFinishesAsFailure() = runBlocking {
        val parent = kotlinx.coroutines.Job()
        val handle = Handle(request)
        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        assertTrue(kotlinx.coroutines.CoroutineScope(parent).launchClaimedRun(
            handle, AutoCloseable { done.complete(Unit) },
        ) {})
        done.await()
        assertTrue(handle.session.isTerminal)
        assertFalse(checkNotNull(handle.session.terminalResult).ok)
        assertFalse(handle.session.controller.isUserCancelled)
        parent.cancel()
    }

    @Test fun missingCheckpointWriterCannotPublishAnApprovalSuspension() {
        val session = Session(owner.value)
        var published = false
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking { session.suspendForApproval(pending) { published = true } }
        }
        assertEquals("APPROVAL_RECORDER_UNAVAILABLE", failure.message)
        assertFalse(published)
        assertTrue(session.isTerminal)
        val terminal = checkNotNull(session.terminalResult)
        assertFalse(terminal.ok)
        assertEquals("APPROVAL_RECORD_FAILED", terminal.failureCode)
        assertNull(terminal.pause)
    }

    @Test fun approvalCheckpointIncludesTheLatestContextAndNeverIncludesThePromptSummary() {
        val run = RunRequest(owner, RunSource.CHAT, RunMode.CHAT, HostId("native-android"))
        val transcript = listOf(ConversationMessage("assistant", "answer"))
        val context = AgentContextSnapshot(operationId = "context", messages = transcript)
        val session = Session(owner.value) { ticket, saved, snapshot ->
            val body = RunCheckpointCodec.encode(
                run, emptyList(), 1, saved, snapshot, ticket, true, null, "fingerprint",
            )
            val json = JSONObject(body)
            assertEquals(owner.value, json.getString("run_id"))
            assertTrue(json.getBoolean("on_device_only"))
            assertEquals(1, json.getInt("omitted_input_images"))
            assertEquals("answer", json.getJSONArray("transcript").getJSONObject(0).getString("content"))
            assertEquals("context", json.getJSONObject("context").getString("operationId"))
            val approval = json.getJSONObject("pending_approval")
            assertEquals(ticket.approvalId, approval.getString("approval_id"))
            assertEquals("fingerprint", approval.getString("direct_media_fingerprint"))
            assertFalse(body.contains("private summary"))
        }
        session.updateTranscript(transcript)
        session.updateContext(context)
        val suspended = runBlocking { session.suspendForApproval(pending.copy(summaryJson = """{"secret":"private summary"}""")) }
        assertSame(suspended, session.terminalResult)
        assertEquals(pending.approvalId, suspended.pause?.pendingCallId)
    }

    @Test fun callerMutationCannotChangeProvenanceOrStealAnotherRunsSnapshot() {
        val handle = Handle(request)
        val sources = mutableSetOf("dev.first")
        val requests = mutableSetOf("00000000-0000-4000-8000-000000000001")
        val receipt = checkNotNull(handle.supplement("test", "id", sources, requests))
        sources.clear()
        requests.clear()
        assertNull(handle.supplement("test", "id"))
        val queued = checkNotNull(handle.session.controller.pollSteeringMessage())
        assertEquals(setOf("dev.first"), queued.sourcePluginIds)
        assertEquals(receipt, handle.supplement("test", "id", queued.sourcePluginIds, queued.sourcePluginRequestIds))
        val payload = AgentUiHandoffPayload.from(checkNotNull(handle.snapshotRequest().handoff).payload)
        assertEquals(queued.sourcePluginIds, payload.supplements.single().sourcePluginIds)
        assertEquals(queued.sourcePluginRequestIds, payload.supplements.single().sourcePluginRequestIds)
        assertThrows(IllegalStateException::class.java) { handle.snapshotRequest(request.copy(runId = "other")) }
    }
}
