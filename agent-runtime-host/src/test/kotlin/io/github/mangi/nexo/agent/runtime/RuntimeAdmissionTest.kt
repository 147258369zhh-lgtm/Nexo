package io.github.mangi.nexo.agent.runtime

import android.app.Application
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.workflow.WorkflowStoreEngine
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.AgentPermissionState
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RuntimeAdmissionTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val request = AgentRuntimeWire.RunRequest(
        runId = "admission", prompt = "text", images = emptyList(),
        config = ModelConfig(baseUrl = "https://example.invalid", apiKey = "", model = "test", systemPrompt = ""),
        history = listOf(ConversationMessage("user", sourcePluginRequestIds = setOf("current", "older", "supplement"))),
    )
    private val canonical = NexoRunMapper.fromLegacy(request).request
    private val controller = testRunController()
    private val links = mutableListOf<Pair<String, Set<String>>>()
    private val inputs = RuntimeInputAdmission(
        appContext = context,
        inputs = { error("input storage unavailable") },
        approvals = { ApprovalLearningStore(context) },
        linkRun = { id, ids, entry ->
            assertEquals(canonical.runId.value, id)
            links += entry to ids
        },
        boundary = { AgentToolPolicy.UNRESTRICTED },
        permissions = { AgentPermissionState(AgentPermissionMode.MANUAL_APPROVAL, 1, 0, 0) },
    )
    private val workflow = RuntimeWorkflowAdmission(
        appContext = context,
        workflow = { WorkflowStoreEngine(context.filesDir) },
        ledger = { error("unexpected ledger") },
        autoEscalation = { error("unexpected escalation") },
        policyFactory = { _, _, _, _, _, _, _, _ -> error("unexpected policy") },
        recordTrace = { _, _, _, _, _, _, _ -> error("unexpected trace") },
    )

    @Test fun currentAndSupplementSourcesAreNotCountedAgainAsHistory() = runBlocking {
        val handoff = AgentUiHandoffPayload(
            "conversation", sourcePluginRequestIds = setOf("current"),
            promptSupplement = AgentUiHandoffPayload.Supplement(1, "extra", 0, sourcePluginRequestIds = setOf("supplement")),
        )
        val binding = inputs.bind(request, canonical, controller, handoff)
        assertEquals(listOf("prompt" to setOf("current", "supplement"), "history" to setOf("older")), links)
        assertSame(binding.approvalSession, controller.approvalSession)
        assertSame(binding.approvalPolicy, controller.approvalPolicy)
        assertEquals(AgentPermissionMode.MANUAL_APPROVAL, binding.approvalPolicy.currentMode)
        assertEquals(request.prompt, binding.approvalSession.task)
        assertSame(request.config, binding.currentModel.get())
        assertNull(binding.recoveredInput)
    }

    @Test fun absentResumePolicyDoesNotBindApprovals() = runBlocking {
        val failure = runCatching {
            inputs.bind(request.copy(resumedFromRunId = "old"), canonical, controller, null)
        }.exceptionOrNull()
        assertEquals("RESUME_POLICY_MISSING", failure?.message)
        assertNull(controller.approvalSession)
        assertNull(controller.approvalPolicy)
    }

    @Test fun missingLocalProcessingMarkerStopsBeforeApprovalBinding() = runBlocking {
        controller.requireOnDeviceProcessing()
        val failure = runCatching { inputs.bind(request, canonical, controller, null) }.exceptionOrNull()
        assertEquals("input storage unavailable", failure?.message)
        assertNull(controller.approvalPolicy)
    }

    @Test fun staleCommandFailsBeforePolicyAttachmentOrLedgerAccess() = runBlocking {
        val stale = WorkflowCommand("scope", RunMode.PLAN, "old", 7, null, null, "READY")
        val payload = AgentUiHandoffPayload("scope", "PLAN", workflowCommand = stale)
        val failure = runCatching {
            workflow.bind(request, canonical.copy(mode = RunMode.PLAN), controller, payload, null, null)
        }.exceptionOrNull()
        assertEquals("WORKFLOW_VERSION_CHANGED", (failure as? AgentModelFailure)?.code)
        assertNull(controller.workflowPolicy)
    }

    @Test fun resumedApprovalUsesOnlyOriginAndImmediateParentWithTheirCanonicalIds() {
        val resumed = request.copy(runId = "a-resume-b-resume-c", resumedFromRunId = "root")
        assertEquals(
            setOf("root", NexoRunMapper.canonicalRunId("root").value, "a-resume-b", NexoRunMapper.canonicalRunId("a-resume-b").value),
            workflow.previousRunIds(resumed),
        )
        assertTrue(workflow.previousRunIds(request.copy(resumedFromRunId = " ")).isEmpty())
    }

    @Test fun meetingWithoutConversationGetsOnlyTheExistingInputInstruction() = runBlocking {
        val binding = workflow.bind(request, canonical.copy(mode = RunMode.MEETING_HOST), controller, null, "meeting", null)
        assertFalse(binding.safeInputReplay)
        assertNull(binding.workflowPolicy)
        assertEquals("缺少必要的用户决定时单独调用 request_user_input，普通回答不能作为权限审批。", binding.workflowModeInstruction)
        val simple = workflow.bind(request, canonical.copy(mode = RunMode.SIMPLE), controller, null, "meeting", null)
        assertTrue(simple.simpleChatMode)
        assertNull(simple.workflowModeInstruction)
    }
}
