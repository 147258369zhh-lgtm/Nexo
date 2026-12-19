package io.github.mangi.nexo.agent.workflow

import org.junit.Assert.assertNull
import android.app.Application
import io.github.mangi.nexo.agent.capability.NexoCapabilityDirectory
import io.github.mangi.nexo.agent.capability.NexoExecutionGate
import io.github.mangi.nexo.agent.capability.NexoLazyToolCatalog
import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import io.github.mangi.nexo.agent.control.NexoControlSchema
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentWorkflowToolCatalog
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.NexoExecutionRecorder
import io.github.mangi.nexo.agent.runtime.RunToolSelection
import io.github.mangi.nexo.agent.runtime.RunToolArguments
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.PlanId
import io.github.zhh_lgtm.nexo.kernel.api.PlanStep
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.SessionId
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class PlanGoalAutoEscalationAuditTest {
    @org.junit.Before fun initializePolicyStorage() {
        io.github.mangi.nexo.data.datastore.SettingsDataStore.init(RuntimeEnvironment.getApplication())
    }

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = "audit-workflow-scope"

    @Before
    fun setUp() {
        File(context.filesDir, "workflow-state").deleteRecursively()
    }

    @After
    fun tearDown() {
        File(context.filesDir, "workflow-state").deleteRecursively()
    }

    private fun baseWireRequest(prompt: String = "帮我审计项目代码", terminalTools: Boolean = true) =
        AgentRuntimeWire.RunRequest(
            runId = "run-audit-1",
            prompt = prompt,
            images = emptyList(),
            config = ModelConfig(
                baseUrl = "https://fixture.invalid",
                apiKey = "fixture",
                model = "fixture",
                systemPrompt = "",
                supportsTools = true,
                terminalTools = terminalTools,
            ),
        )

    @Test
    fun initialToolIdsExposeWorkflowUserInputAndCodeAuditToolsInPlanGoalAndAutoChatModes() {
        val req = baseWireRequest()

        val planTools = RunToolSelection.computeInitialToolIds(
            request = req,
            mode = RunMode.PLAN,
            hasWorkflowPolicy = true,
            allowAutoEscalation = false,
            hasWorkflowScope = true,
            hasMeeting = false,
            hasUiPayload = true,
            hasRecoveredInput = false,
            hasRoleplay = false,
            hasProject = false,
            hasInstalledSkills = false,
            memoryEnabled = false,
            hasMemoryScopes = false,
            trustedMemoryTurn = false,
        )
        assertTrue("plan_manage" in planTools)
        assertTrue("request_user_input" in planTools)
        assertTrue("notepad_manage" in planTools)
        assertTrue("read_file" in planTools)
        assertTrue("list_directory" in planTools)
        assertTrue("grep_files" in planTools)
        assertTrue("glob_files" in planTools)
        assertTrue("stat_file" in planTools)

        val goalTools = RunToolSelection.computeInitialToolIds(
            request = req,
            mode = RunMode.GOAL,
            hasWorkflowPolicy = true,
            allowAutoEscalation = false,
            hasWorkflowScope = true,
            hasMeeting = false,
            hasUiPayload = true,
            hasRecoveredInput = false,
            hasRoleplay = false,
            hasProject = false,
            hasInstalledSkills = false,
            memoryEnabled = false,
            hasMemoryScopes = false,
            trustedMemoryTurn = false,
        )
        assertTrue("goal_manage" in goalTools)
        assertTrue("plan_manage" in goalTools)
        assertTrue("request_user_input" in goalTools)
        assertTrue("read_file" in goalTools)

        val chatAutoTools = RunToolSelection.computeInitialToolIds(
            request = req,
            mode = RunMode.CHAT,
            hasWorkflowPolicy = true,
            allowAutoEscalation = true,
            hasWorkflowScope = true,
            hasMeeting = false,
            hasUiPayload = true,
            hasRecoveredInput = false,
            hasRoleplay = false,
            hasProject = false,
            hasInstalledSkills = false,
            memoryEnabled = false,
            hasMemoryScopes = false,
            trustedMemoryTurn = false,
        )
        assertTrue("plan_manage" in chatAutoTools)
        assertTrue("goal_manage" in chatAutoTools)
        assertTrue("request_user_input" in chatAutoTools)

        val simpleTools = RunToolSelection.computeInitialToolIds(
            request = req,
            mode = RunMode.SIMPLE,
            hasWorkflowPolicy = false,
            allowAutoEscalation = false,
            hasWorkflowScope = true,
            hasMeeting = false,
            hasUiPayload = true,
            hasRecoveredInput = false,
            hasRoleplay = false,
            hasProject = false,
            hasInstalledSkills = true,
            memoryEnabled = true,
            hasMemoryScopes = true,
            trustedMemoryTurn = true,
        )
        assertTrue(simpleTools.isEmpty())
    }

    @Test
    fun structuredUserInputAndMinimalPlanStepsPassSchemaValidationAndStripOptionalNulls() {
        val inputSchema = NexoToolDescriptors.schemas.getValue("request_user_input")
        val structuredInput = JSONObject().put(
            "questions",
            JSONArray().put(
                JSONObject()
                    .put("id", "audit_scope")
                    .put("question", "请选择要审计的代码范围")
                    .put("kind", "single")
                    .put(
                        "options",
                        JSONArray()
                            .put(JSONObject().put("id", "all").put("label", "全仓核心模块"))
                            .put(JSONObject().put("id", "runtime").put("label", "仅 Runtime 与计划模式")),
                    ),
            ),
        )
        NexoControlSchema.validate(inputSchema, structuredInput)

        val planSchema = NexoToolDescriptors.schemas.getValue("plan_manage")
        val rawCall = AgentToolProtocol.ToolCall(
            id = "call-1",
            name = "plan_manage",
            argumentsJson = JSONObject()
                .put("action", "replace")
                .put("goal_id", JSONObject.NULL)
                .put("plan_id", JSONObject.NULL)
                .put(
                    "steps",
                    JSONArray().put(
                        JSONObject()
                            .put("id", "audit")
                            .put("title", "审计核心源码")
                            .put("estimated_cost", JSONObject.NULL),
                    ),
                ).toString(),
        )
        val normalized = RunToolArguments.normalizeWorkflowToolCall(rawCall)
        val normalizedArgs = JSONObject(normalized.argumentsJson)
        assertFalse(normalizedArgs.has("goal_id"))
        assertFalse(normalizedArgs.has("plan_id"))
        assertFalse(normalizedArgs.getJSONArray("steps").getJSONObject(0).has("estimated_cost"))
        NexoControlSchema.validate(planSchema, normalizedArgs)

        // Non-workflow tools are never altered by workflow null stripping.
        val writeCall = AgentToolProtocol.ToolCall(
            id = "call-2",
            name = "write_file",
            argumentsJson = JSONObject().put("path", "/tmp/a.txt").put("content", JSONObject.NULL).toString(),
        )
        assertEquals(writeCall.argumentsJson, RunToolArguments.normalizeWorkflowToolCall(writeCall).argumentsJson)
    }

    @Test
    fun chatAutoEscalationRevertsOnFailureAndSupportsStatusAndAdoptContinuation() = runBlocking {
        NexoExecutionStore(context).use { execStore ->
            val store = GoalPlanNotepadStore.get(context)
            val run1 = RunRequest(RunId("run-auto-1"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"), sessionId = SessionId(scope))
            val controller1 = AgentRunController()
            val recorder1 = NexoExecutionRecorder(execStore, run1)
            recorder1.bindController(controller1)
            recorder1.start()
            val policy1 = WorkflowRunPolicy(
                mode = RunMode.CHAT,
                runId = run1.runId.value,
                scope = scope,
                reviewOnly = false,
                resumeAllowed = false,
                allowAutoEscalation = true,
            ) { store.executionSnapshot(scope) }
            controller1.workflowPolicy = policy1
            try {
                // Failed Goal promotion rolls back. A Chat checklist alone never changes mode.
                val failed = RuntimeInvocationScope.withControllerSuspend(controller1) {
                    WorkflowToolExecutor.execute(context, scope, "goal_manage", JSONObject()
                        .put("action", "create").put("objective", "")
                        .put("completion_criteria", JSONArray().put("Checked")))
                }
                assertFalse(failed.getBoolean("ok"))
                assertEquals(RunMode.CHAT, policy1.mode)
                assertNull(store.executionSnapshot(scope).goal)
                val badReplace = RuntimeInvocationScope.withControllerSuspend(controller1) {
                    WorkflowToolExecutor.execute(
                        context,
                        scope,
                        "plan_manage",
                        JSONObject()
                            .put("action", "replace")
                            .put("expected_revision", 9)
                            .put("steps", JSONArray().put(JSONObject().put("id", "s1").put("title", "Audit"))),
                    )
                }
                assertFalse(badReplace.getBoolean("ok"))
                assertEquals("PLAN_REVISION_CONFLICT", badReplace.getString("code"))
                assertEquals(RunMode.CHAT, policy1.mode)

                // Chat accepts a lightweight checklist without an explicit revision.
                val created = RuntimeInvocationScope.withControllerSuspend(controller1) {
                    WorkflowToolExecutor.execute(
                        context,
                        scope,
                        "plan_manage",
                        JSONObject()
                            .put("action", "replace")
                            .put("review_only", true)
                            .put("steps", JSONArray().put(JSONObject().put("id", "audit").put("title", "审计代码").put("effect", "READ"))),
                    )
                }
                assertTrue(created.toString(), created.getBoolean("ok"))
                assertFalse(created.has("mode_escalated"))
                assertEquals(RunMode.CHAT, policy1.mode)
                assertFalse(requireNotNull(store.executionSnapshot(scope).checklist).reviewOnly)
            } finally {
                recorder1.finish(AgentRuntimeWire.RunResult(run1.runId.value, true, "plan presented"), false)
                controller1.cancel()
            }

            // Turn 2 in CHAT mode: status exposes checklist & revision, and explicit resume adopts & clears reviewOnly.
            val run2 = RunRequest(RunId("run-auto-2"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"), sessionId = SessionId(scope))
            val controller2 = AgentRunController()
            val recorder2 = NexoExecutionRecorder(execStore, run2)
            recorder2.bindController(controller2)
            recorder2.start()
            val policy2 = WorkflowRunPolicy(
                mode = RunMode.CHAT,
                runId = run2.runId.value,
                scope = scope,
                reviewOnly = false,
                resumeAllowed = true,
                allowAutoEscalation = true,
            ) { store.executionSnapshot(scope) }
            controller2.workflowPolicy = policy2
            try {
                val status = RuntimeInvocationScope.withControllerSuspend(controller2) {
                    WorkflowToolExecutor.execute(context, scope, "plan_manage", JSONObject().put("action", "status"))
                }
                assertTrue(status.getBoolean("ok"))
                assertEquals(1L, status.getJSONObject("plan").getLong("revision"))
                assertEquals(1L, status.getLong("current_revision"))

                assertTrue(policy2.allows("plan_manage", EffectClass.REVERSIBLE_WRITE, JSONObject().put("action", "adopt")))
                val adopted = RuntimeInvocationScope.withControllerSuspend(controller2) {
                    WorkflowToolExecutor.execute(
                        context,
                        scope,
                        "plan_manage",
                        JSONObject().put("action", "adopt").put("expected_revision", 1),
                    )
                }
                assertTrue(adopted.toString(), adopted.getBoolean("ok"))
                assertEquals(RunMode.CHAT, policy2.mode)
                assertFalse(adopted.has("mode_escalated"))
                assertEquals(run2.runId.value, store.executionSnapshot(scope).checklist?.executionRunId)
                assertFalse(store.executionSnapshot(scope).checklist!!.reviewOnly)
            } finally {
                recorder2.finish(AgentRuntimeWire.RunResult(run2.runId.value, true, "done"), false)
                controller2.cancel()
            }
        }
    }

    @Test
    fun lazyCatalogInPlanModeExposesResearchBeforeAndDuringReadStepsWithoutGrantingWrites() {
        val directory = NexoCapabilityDirectory.get(context)
        val initialIds = RunToolSelection.computeInitialToolIds(
            request = baseWireRequest(),
            mode = RunMode.PLAN,
            hasWorkflowPolicy = true,
            allowAutoEscalation = false,
            hasWorkflowScope = true,
            hasMeeting = false,
            hasUiPayload = true,
            hasRecoveredInput = false,
            hasRoleplay = false,
            hasProject = false,
            hasInstalledSkills = false,
            memoryEnabled = false,
            hasMemoryScopes = false,
            trustedMemoryTurn = false,
        )
        val catalog = NexoLazyToolCatalog(
            directory = directory,
            toolAllowed = { true },
            discoveryAllowed = { true },
            initialToolIds = initialIds,
        )
        val fullCatalog = AgentWorkflowToolCatalog.schemas().also { arr ->
            listOf("read_file", "list_directory", "grep_files", "glob_files", "stat_file").forEach { id ->
                arr.put(
                    JSONObject().put("type", "function").put(
                        "function",
                        JSONObject().put("name", id).put("description", id).put("parameters", JSONObject().put("type", "object")),
                    ),
                )
            }
        }
        val local = catalog.localSchemas(fullCatalog)
        val localNames = (0 until local.length()).map { local.getJSONObject(it).getJSONObject("function").getString("name") }.toSet()

        var snapshot = WorkflowSnapshot(scope)
        val policy = WorkflowRunPolicy(RunMode.PLAN, "run-plan", scope, reviewOnly = false, requirePlanReview = true) { snapshot }
        policy.beginModelRound()
        // Research and clarification are available immediately, before a checklist exists.
        val round1Visible = localNames.filter { policy.visible(it, NexoToolDescriptors.describe(it)!!.effectClass) }.toSet()
        assertTrue("plan_manage" in round1Visible)
        assertTrue("request_user_input" in round1Visible)
        assertTrue(round1Visible.containsAll(setOf("read_file", "list_directory", "grep_files", "glob_files", "stat_file")))
        assertTrue(policy.visible("subagent", EffectClass.HIGH_RISK))
        assertTrue(policy.requiresReadOnlySubagent())
        assertFalse(policy.visible("write_file", EffectClass.REVERSIBLE_WRITE))

        // Updating the checklist must not change a read-only delegation into a writable one.
        snapshot = snapshot.copy(
            checklist = PlanDocument(
                planId = PlanId("p1"),
                goalId = null,
                revision = 2,
                steps = listOf(PlanStep("audit", "审计代码", "", effectClass = EffectClass.READ, verification = "输出报告", reversible = true)),
                executionRunId = "run-plan",
                progress = mapOf("audit" to io.github.zhh_lgtm.nexo.kernel.api.PlanStepProgress(io.github.zhh_lgtm.nexo.kernel.api.PlanStepState.RUNNING)),
            ),
        )
        policy.beginModelRound()
        val round2Visible = localNames.filter { policy.visible(it, NexoToolDescriptors.describe(it)!!.effectClass) }.toSet()
        assertTrue("read_file" in round2Visible)
        assertTrue("list_directory" in round2Visible)
        assertTrue("grep_files" in round2Visible)
        assertTrue("glob_files" in round2Visible)
        assertTrue("stat_file" in round2Visible)
        assertTrue(policy.requiresReadOnlySubagent())
        assertFalse(policy.visible("write_file", EffectClass.REVERSIBLE_WRITE))
    }

    @Test
    fun stageDenialReasonGivesActionablePlanGuidance() = runBlocking {
        val controller = AgentRunController()
        val policy = WorkflowRunPolicy(RunMode.PLAN, "run-1", scope, reviewOnly = false, requirePlanReview = true) { WorkflowSnapshot(scope) }
        controller.workflowPolicy = policy
        val allowed = NexoExecutionGate.authorize(
            context = context,
            request = baseWireRequest(),
            toolName = "read_file",
            arguments = JSONObject().put("path", "/workspace/Main.kt"),
            controller = controller,
            grantExpiresAt = System.currentTimeMillis() + 60_000L,
            workflowScopeId = scope,
        )
        assertEquals(CapabilityAuthorization.Allowed, allowed)
        val denied = NexoExecutionGate.authorize(
            context = context,
            request = baseWireRequest(),
            toolName = "write_file",
            arguments = JSONObject().put("path", "/workspace/Main.kt").put("content", "draft"),
            controller = controller,
            grantExpiresAt = System.currentTimeMillis() + 60_000L,
            workflowScopeId = scope,
        ) as CapabilityAuthorization.Denied
        assertEquals("WORKFLOW_STAGE_DENIED", denied.code)
        assertTrue(denied.reason, denied.reason.contains("write_file"))
        assertTrue(denied.reason, denied.reason.contains("只读") && denied.reason.contains("用户确认"))
        assertFalse(denied.reason, denied.reason.contains("progress"))
    }
}
