package io.github.mangi.nexo.agent.workflow

import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import android.app.Application
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.capability.appCapabilityDirectory
import io.github.mangi.nexo.agent.capability.NexoLazyToolCatalog
import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import io.github.mangi.nexo.agent.control.NexoControlSchema
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentWorkflowToolCatalog
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.AgentUiHandoffPayload
import io.github.mangi.nexo.agent.runtime.NexoExecutionRecorder
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.mangi.nexo.agent.runtime.RunBudgetConfirmation
import io.github.zhh_lgtm.nexo.run.input.RunInputForms
import io.github.mangi.nexo.agent.runtime.RunJournal
import io.github.mangi.nexo.agent.runtime.RunToolSelection
import io.github.mangi.nexo.agent.runtime.RunToolArguments
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.runtime.RuntimeApprovalSuspensions
import io.github.mangi.nexo.agent.runtime.handleApprovalDecision
import io.github.mangi.nexo.agent.runtime.SuspendedRunRequestStore
import io.github.mangi.nexo.agent.runtime.WorkflowContinuationCheck
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.ui.markdown.LatexToUnicodeFormatter
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.PlanId
import io.github.zhh_lgtm.nexo.kernel.api.PlanStep
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepProgress
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.SessionId
import io.github.zhh_lgtm.nexo.run.RunBudgetDimension
import io.github.zhh_lgtm.nexo.run.SoftRunBudgetLimit
import java.io.File
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ReviewAuditRegressionTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = "review-audit-scope"

    @Before
    fun setUp() {
        File(context.filesDir, "workflow-state").deleteRecursively()
    }

    @After
    fun tearDown() {
        File(context.filesDir, "workflow-state").deleteRecursively()
    }

    private fun fixtureConfig(terminalTools: Boolean = true) = ModelConfig(
        baseUrl = "https://fixture.invalid",
        apiKey = "fixture",
        model = "fixture",
        systemPrompt = "",
        supportsTools = true,
        terminalTools = terminalTools,
    )

    @Test
    fun chatAutoEscalatedGoalCanBeResumedViaPlanAdoptAndGoalReplaceAndPause() = runBlocking {
        NexoExecutionStore(context).use { execStore ->
            val store = GoalPlanNotepadStore.get(context)
            // Turn 1: CHAT auto-escalates to GOAL, creates goal + plan, transitions to WAITING_PLAN_APPROVAL
            val run1 = RunRequest(RunId("run-chat-goal-1"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"), sessionId = SessionId(scope))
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
            val goalId: String
            try {
                val created = RuntimeInvocationScope.withControllerSuspend(controller1) {
                    WorkflowToolExecutor.execute(
                        context,
                        scope,
                        "goal_manage",
                        JSONObject()
                            .put("action", "create")
                            .put("objective", "完成完整代码审计并修复所有核心缺陷")
                            .put("completion_criteria", JSONArray().put("关键路径单测通过")),
                    )
                }
                assertTrue(created.toString(), created.getBoolean("ok"))
                assertEquals("GOAL", created.getString("mode_escalated"))
                goalId = created.getJSONObject("goal").getString("goal_id")

                val planned = RuntimeInvocationScope.withControllerSuspend(controller1) {
                    WorkflowToolExecutor.execute(
                        context,
                        scope,
                        "plan_manage",
                        JSONObject()
                            .put("action", "replace")
                            .put("goal_id", goalId)
                            .put(
                                "steps",
                                JSONArray().put(
                                    JSONObject().put("id", "s1").put("title", "审计代码").put("effect", "READ"),
                                ),
                            ),
                    )
                }
                assertTrue(planned.toString(), planned.getBoolean("ok"))

                val startPlanning = RuntimeInvocationScope.withControllerSuspend(controller1) {
                    WorkflowToolExecutor.execute(
                        context,
                        scope,
                        "goal_manage",
                        JSONObject()
                            .put("action", "transition")
                            .put("goal_id", goalId)
                            .put("transition", "start_planning"),
                    )
                }
                assertTrue(startPlanning.toString(), startPlanning.getBoolean("ok"))
            } finally {
                recorder1.finish(AgentRuntimeWire.RunResult(run1.runId.value, true, "planned"), false)
                controller1.cancel()
            }

            // Only the approved goal transition promotes this turn. Chat cards use the separate checklist.
            val run2 = RunRequest(RunId("run-chat-goal-2"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"), sessionId = SessionId(scope))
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
                val start = async(Dispatchers.Default) {
                    RuntimeInvocationScope.withControllerSuspend(controller2) {
                        WorkflowToolExecutor.execute(context, scope, "goal_manage", JSONObject()
                            .put("action", "transition").put("goal_id", goalId).put("transition", "start_running"))
                    }
                }
                val approval = withTimeout(5_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                assertEquals("workflow.goal.start_running", approval.capabilityId)
                assertEquals(GoalState.WAITING_PLAN_APPROVAL, store.executionSnapshot(scope).goal?.state)
                assertTrue(NexoAppControlConfirmation.approve(approval.id))
                val started = withTimeout(5_000) { start.await() }
                assertEquals(started.toString(), "GOAL", started.getString("mode_escalated"))
                assertEquals(GoalState.RUNNING, store.executionSnapshot(scope).goal?.state)
                val adopted = RuntimeInvocationScope.withControllerSuspend(controller2) {
                    WorkflowToolExecutor.execute(
                        context,
                        scope,
                        "plan_manage",
                        JSONObject().put("action", "adopt").put("expected_revision", 1),
                    )
                }
                assertTrue(adopted.toString(), adopted.getBoolean("ok"))
                assertFalse(adopted.has("mode_escalated"))
                assertEquals(RunMode.GOAL, policy2.mode)
                assertEquals(run2.runId.value, store.executionSnapshot(scope).plan?.executionRunId)
                assertTrue(policy2.ownsActiveGoal(requireNotNull(store.executionSnapshot(scope).goal).goalId))
            } finally {
                recorder2.finish(AgentRuntimeWire.RunResult(run2.runId.value, true, "resumed"), false)
                controller2.cancel()
            }

            // A later Chat turn can explicitly pause the active goal without replacing its plan.
            val run3 = RunRequest(RunId("run-chat-goal-3"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"), sessionId = SessionId(scope))
            val controller3 = AgentRunController()
            val recorder3 = NexoExecutionRecorder(execStore, run3)
            recorder3.bindController(controller3)
            recorder3.start()
            val policy3 = WorkflowRunPolicy(
                mode = RunMode.CHAT,
                runId = run3.runId.value,
                scope = scope,
                reviewOnly = false,
                resumeAllowed = true,
                allowAutoEscalation = true,
            ) { store.executionSnapshot(scope) }
            controller3.workflowPolicy = policy3
            try {
                val snap = store.executionSnapshot(scope)
                assertEquals(GoalState.RUNNING, snap.goal?.state)
                val paused = RuntimeInvocationScope.withControllerSuspend(controller3) {
                    WorkflowToolExecutor.execute(context, scope, "goal_manage", JSONObject()
                        .put("action", "transition").put("goal_id", goalId).put("transition", "pause"))
                }
                assertTrue(paused.toString(), paused.getBoolean("ok"))
                assertEquals(RunMode.GOAL, policy3.mode)
                assertEquals(GoalState.PAUSED, store.executionSnapshot(scope).goal?.state)
                assertEquals(snap.plan, store.executionSnapshot(scope).plan)
                assertEquals(null, store.executionSnapshot(scope).checklist)
            } finally {
                recorder3.finish(AgentRuntimeWire.RunResult(run3.runId.value, true, "ok"), false)
                controller3.cancel()
            }
        }
    }

    @Test
    fun approvalInboxResumePreservesEscalatedWorkflowModeAndTransfersRunningStepOwnership() = runBlocking {
        val store = GoalPlanNotepadStore.get(context)
        val rawRunId = "run-apr-suspend-1"
        val canonicalRunId = NexoRunMapper.canonicalRunId(rawRunId)
        val handoff = AgentRuntimeWire.EntryHandoff(
            id = "h-1",
            source = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
            payload = AgentUiHandoffPayload(conversationId = scope, workflowMode = "CHAT").toJson(),
        )
        val originalRequest = AgentRuntimeWire.RunRequest(
            runId = rawRunId,
            prompt = "帮我修改配置",
            config = fixtureConfig(),
            images = emptyList(),
            handoff = handoff,
        )

        // Create an active PLAN checklist with a running WRITE step owned by canonicalRunId
        val suspendedPolicy = WorkflowRunPolicy(
            mode = RunMode.CHAT,
            runId = canonicalRunId.value,
            scope = scope,
            reviewOnly = false,
            resumeAllowed = false,
            allowAutoEscalation = true,
        ) { store.executionSnapshot(scope) }
        assertTrue(suspendedPolicy.escalateFromChat(RunMode.PLAN))
        assertFalse(suspendedPolicy.allows("write_file", EffectClass.REVERSIBLE_WRITE, JSONObject()))
        assertTrue(
            store.checklistManage(
                scope,
                JSONObject()
                    .put("action", "replace")
                    .put(
                        "steps",
                        JSONArray()
                            .put(JSONObject().put("id", "edit").put("title", "修改文件").put("effect", "REVERSIBLE_WRITE"))
                            .put(JSONObject().put("id", "cleanup").put("title", "清理缓存").put("effect", "DESTRUCTIVE").put("depends_on", JSONArray().put("edit"))),
                    ),
                suspendedPolicy,
                ReviewedProposal("## 可执行计划\n1. 修改文件\n核验：文件修改完成\n2. 清理缓存\n核验：缓存已清理", "帮我修改配置"),
            ).getBoolean("ok"),
        )
        val savedChecklist = requireNotNull(store.executionSnapshot(scope).checklist)
        assertTrue(savedChecklist.reviewOnly)
        val adopted = store.checklistManage(scope, JSONObject().put("action", "adopt")
            .put("expected_revision", savedChecklist.revision), suspendedPolicy)
        assertEquals("CHECKLIST_RESUME_REQUIRES_USER", adopted.getString("code"))
        val approvedPolicy = WorkflowRunPolicy(RunMode.PLAN, canonicalRunId.value, scope,
            reviewOnly = false, resumeAllowed = true) { store.executionSnapshot(scope) }
        assertTrue(store.checklistManage(scope, JSONObject().put("action", "adopt")
            .put("expected_revision", savedChecklist.revision), approvedPolicy).getBoolean("ok"))
        assertEquals(EffectClass.REVERSIBLE_WRITE, savedChecklist.steps[0].effectClass)
        assertTrue(savedChecklist.steps[0].reversible)
        assertEquals(EffectClass.HIGH_RISK, savedChecklist.steps[1].effectClass)
        assertFalse(savedChecklist.steps[1].reversible)
        assertTrue(
            store.checklistManage(
                scope,
                JSONObject()
                    .put("action", "progress")
                    .put("step_id", "edit")
                    .put("status", "running")
                    .put("expected_revision", savedChecklist.revision + 1),
                approvedPolicy,
            ).getBoolean("ok"),
        )

        val approvalId = "apr-inbox-12345678"
        val pendingReq = PendingApprovalRequest(
            approvalId = approvalId,
            runId = canonicalRunId,
            toolName = "write_file",
            origin = "local_user",
            riskClass = "standard_write",
            summaryJson = "{}",
            toolCallId = "tc-1",
            argumentsDigest = "a".repeat(64),
            createdAtMs = 1_000L,
            expiresAtMs = 999_999_999_999L,
        )

        val execStore = NexoExecutionStore.get(context)
        val controller = AgentRunController()
        val recorder = NexoExecutionRecorder(
            execStore,
            RunRequest(canonicalRunId, RunSource.CHAT, RunMode.CHAT, HostId("native-android"), sessionId = SessionId(scope)),
        )
        recorder.bindController(controller)
        recorder.start()
        controller.workflowPolicy = approvedPolicy
        recorder.suspendForApproval(
            pending = pendingReq,
            transcript = listOf(
                ConversationMessage(
                    role = "assistant",
                    content = "",
                    toolCallsJson = JSONArray().put(
                        JSONObject()
                            .put("id", "tc-plan")
                            .put("type", "function")
                            .put("function", JSONObject().put("name", "plan_manage").put("arguments", "{\"action\":\"replace\"}")),
                    ).toString(),
                ),
                ConversationMessage(
                    role = "tool",
                    toolCallId = "tc-plan",
                    content = """{"ok":true}""",
                ),
                ConversationMessage(
                    role = "assistant",
                    content = "",
                    toolCallsJson = JSONArray().put(
                        JSONObject()
                            .put("id", "tc-1")
                            .put("type", "function")
                            .put("function", JSONObject().put("name", "write_file").put("arguments", "{}")),
                    ).toString(),
                ),
            ),
            context = null,
        )

        // Verify checkpoint saved workflow_resume metadata
        val checkpoint = RunJournal.get(context).loadCheckpoint(canonicalRunId)
        assertNotNull(checkpoint)
        val checkpointRoot = JSONObject(checkpoint!!.payload)
        assertEquals("PLAN", checkpointRoot.getJSONObject("workflow_resume").getString("mode"))

        // Enqueue inbox item and invoke handleApprovalDecision -> resumedRequest MUST restore workflowMode=PLAN
        PendingApprovalInboxRepository(context).enqueue(
            PendingApprovalItem(
                approvalId = approvalId,
                runId = canonicalRunId.value,
                toolName = "write_file",
                origin = PolicyOrigin.LOCAL_USER,
                risk = PolicyRisk.STANDARD_WRITE,
                status = PendingApprovalStatus.PENDING,
                title = "写入文件",
                who = "本地对话任务",
                what = "write_file",
                target = "config.json",
                reason = "确认写入",
                redLine = null,
                allowForThisRunOption = true,
                learnable = false,
                reasonCode = "MANUAL_MODE_CONFIRM",
                toolCallId = "tc-1",
                argumentsDigest = "a".repeat(64),
                createdAtMs = 1_000L,
                expiresAtMs = System.currentTimeMillis() + 3_600_000L,
            ),
        )
        val suspendedMap = ConcurrentHashMap<String, AgentRuntimeWire.RunRequest>().apply {
            put(rawRunId, originalRequest)
        }
        var capturedResumed: AgentRuntimeWire.RunRequest? = null
        assertTrue(PendingApprovalInboxRepository(context).resolve(approvalId, true) is
            PendingApprovalInboxRepository.ResolutionOutcome.Resolved)
        val handled = RuntimeApprovalSuspensions(
            RuntimeConfigRepository::oauthRuntimeConfigFor, suspendedMap,
        ).handleApprovalDecision(
            context = context,
            payload = AgentRuntimeWire.ApprovalDecisionPayload(
                runId = rawRunId,
                approvalId = approvalId,
                approved = true,
                scope = ApprovalGrantScope.ONCE,
            ),
            startResumedRun = {
                capturedResumed = it
                true
            },
        )
        assertTrue(handled)
        val resumed = requireNotNull(capturedResumed)
        assertTrue(resumed.resumeFromApproval)
        assertEquals("PLAN", AgentUiHandoffPayload.from(resumed.handoff!!.payload).workflowMode)

        // Now verify resumeApprovalCheckpoint transfers running WRITE step ownership to resumed runId
        val resumedCanonical = NexoRunMapper.canonicalRunId(resumed.runId).value
        val resumedPolicy = WorkflowRunPolicy(
            mode = RunMode.PLAN,
            runId = resumedCanonical,
            scope = scope,
            reviewOnly = false,
            resumeAllowed = true,
        ) { store.executionSnapshot(scope) }
        assertFalse(resumedPolicy.owns(store.executionSnapshot(scope).checklist))
        store.resumeApprovalCheckpoint(resumedPolicy, setOf("unrelated"))
        assertFalse(resumedPolicy.owns(store.executionSnapshot(scope).checklist))
        store.resumeApprovalCheckpoint(resumedPolicy, setOf(canonicalRunId.value))
        val transferred = requireNotNull(store.executionSnapshot(scope).checklist)
        assertTrue(resumedPolicy.owns(transferred))
        assertEquals(PlanStepState.RUNNING, transferred.progress.getValue("edit").state)
        assertFalse(transferred.progress.getValue("edit").recoveryVerification)
        assertTrue(
            "After approval-inbox checkpoint transfer, resumed PLAN run must immediately allow retrying the approved write step",
            resumedPolicy.allows("write_file", EffectClass.REVERSIBLE_WRITE, JSONObject()),
        )
        SuspendedRunRequestStore.delete(context, canonicalRunId.value)
    }

    @Test
    fun lazyCatalogDynamicallyUnlocksCodeAuditToolsAfterChatAutoEscalationToPlan() {
        val directory = appCapabilityDirectory(context)
        val req = AgentRuntimeWire.RunRequest("run-dyn-1", "帮我审一下代码", fixtureConfig(), emptyList())
        var snapshot = WorkflowSnapshot(scope)
        val policy = WorkflowRunPolicy(
            mode = RunMode.CHAT,
            runId = "run-dyn-1",
            scope = scope,
            reviewOnly = false,
            allowAutoEscalation = true,
        ) { snapshot }
        val catalog = NexoLazyToolCatalog(
            directory = directory,
            toolAllowed = { true },
            discoveryAllowed = { true },
            initialToolIdsProvider = {
                RunToolSelection.computeInitialToolIds(
                    request = req,
                    mode = policy.mode,
                    hasWorkflowPolicy = true,
                    allowAutoEscalation = policy.allowAutoEscalation,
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
            },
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

        fun exposedNames(): Set<String> {
            val local = catalog.localSchemas(fullCatalog)
            return (0 until local.length()).map { local.getJSONObject(it).getJSONObject("function").getString("name") }.toSet()
        }

        // Chat exposes research tools before planning.
        val before = exposedNames()
        assertTrue("plan_manage" in before)
        assertTrue("read_file" in before)

        // Review keeps reads available and denies writes.
        assertTrue(policy.escalateFromChat(RunMode.PLAN))
        snapshot = snapshot.copy(
            checklist = PlanDocument(
                planId = PlanId("p-dyn"),
                goalId = null,
                revision = 2,
                steps = listOf(PlanStep("audit", "审代码", "", effectClass = EffectClass.READ, verification = "结果", reversible = true)),
                executionRunId = "run-dyn-1",
                progress = mapOf("audit" to PlanStepProgress(PlanStepState.RUNNING)),
            ),
        )
        policy.beginModelRound()
        assertTrue(policy.requiresReadOnlySubagent())
        assertFalse(policy.visible("write_file", EffectClass.REVERSIBLE_WRITE))
        val after = exposedNames().filter { policy.visible(it, NexoToolDescriptors.describe(it)!!.effectClass) }.toSet()
        assertTrue("read_file" in after)
        assertTrue("list_directory" in after)
        assertTrue("grep_files" in after)
        assertTrue("glob_files" in after)
        assertTrue("stat_file" in after)
    }

    @Test
    fun workflowToolNormalizerHandlesRealLlmAliasesExtraKeysAndCaseWhileRejectingInvalidBounds() {
        val inputSchema = NexoToolDescriptors.schemas.getValue("request_user_input")
        val planSchema = NexoToolDescriptors.schemas.getValue("plan_manage")

        // 1. Flat request_user_input with title, allow_other, object options, duplicates, and extra keys
        val flatCall = AgentToolProtocol.ToolCall(
            id = "u1",
            name = "request_user_input",
            argumentsJson = JSONObject()
                .put("title", "选择审计范围")
                .put("allow_other", true)
                .put("placeholder", "自定义输入")
                .put(
                    "options",
                    JSONArray()
                        .put(JSONObject().put("label", "计划与目标"))
                        .put("计划与目标")
                        .put(JSONObject().put("text", "Runtime与插件")),
                )
                .toString(),
        )
        val flatNorm = JSONObject(RunToolArguments.normalizeWorkflowToolCall(flatCall).argumentsJson)
        NexoControlSchema.validate(inputSchema, flatNorm)
        assertEquals("选择审计范围", flatNorm.getString("question"))
        assertTrue(flatNorm.getBoolean("allow_free_text"))
        assertEquals(2, flatNorm.getJSONArray("options").length())

        // 2. Structured questions[] with type="multi_select", max_selections=0, extra keys, and omitted-kind free text question
        val structuredCall = AgentToolProtocol.ToolCall(
            id = "u2",
            name = "request_user_input",
            argumentsJson = JSONObject()
                .put("header", "请确认")
                .put(
                    "questions",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("title", "要审计哪些模块？")
                                .put("type", "multi_select")
                                .put("max_selections", 0)
                                .put("placeholder", "选一项或多项")
                                .put(
                                    "options",
                                    JSONArray()
                                        .put(JSONObject().put("text", "计划模式").put("hint", "含弹窗和自动切换").put("extra_flag", true))
                                        .put(JSONObject().put("value", "插件沙箱")),
                                ),
                        )
                        .put(
                            JSONObject()
                                .put("title", "补充仓库路径")
                                .put("max_length", 0),
                        ),
                )
                .toString(),
        )
        val structuredNorm = JSONObject(RunToolArguments.normalizeWorkflowToolCall(structuredCall).argumentsJson)
        NexoControlSchema.validate(inputSchema, structuredNorm)
        val parsedQuestions = RunInputForms.parse(structuredNorm)
        assertEquals(2, parsedQuestions.size)
        assertEquals("multiple", parsedQuestions[0].kind)
        assertEquals("计划模式", parsedQuestions[0].options[0].label)
        assertEquals("含弹窗和自动切换", parsedQuestions[0].options[0].description)
        assertEquals("text", parsedQuestions[1].kind)

        // 3. Invalid kind is still rejected
        val badKindCall = AgentToolProtocol.ToolCall(
            id = "u3",
            name = "request_user_input",
            argumentsJson = JSONObject()
                .put("questions", JSONArray().put(JSONObject().put("id", "q1").put("question", "x").put("kind", "invalid_kind")))
                .toString(),
        )
        val badNorm = JSONObject(RunToolArguments.normalizeWorkflowToolCall(badKindCall).argumentsJson)
        assertThrows(Exception::class.java) { NexoControlSchema.validate(inputSchema, badNorm) }

        // 4. plan_manage with lowercase effect and extra step keys
        val planCall = AgentToolProtocol.ToolCall(
            id = "p1",
            name = "plan_manage",
            argumentsJson = JSONObject()
                .put("action", "replace")
                .put(
                    "steps",
                    JSONArray().put(
                        JSONObject()
                            .put("id", "audit")
                            .put("name", "扫描代码")
                            .put("effect", "read")
                            .put("status", "pending")
                            .put("notes", "额外注释"),
                    ),
                )
                .toString(),
        )
        val planNorm = JSONObject(RunToolArguments.normalizeWorkflowToolCall(planCall).argumentsJson)
        NexoControlSchema.validate(planSchema, planNorm)
        val step0 = planNorm.getJSONArray("steps").getJSONObject(0)
        assertEquals("扫描代码", step0.getString("title"))
        assertEquals("READ", step0.getString("effect"))
        assertEquals("pending", step0.getString("status"))
        assertFalse(step0.has("notes"))
    }

    @Test
    fun workflowContinuationCheckRecognizesNaturalPlanApprovalPhrasesWithoutFalsePositives() {
        listOf(
            "请继续上次的目标",
            "Resume the checklist",
            "按此计划执行",
            "好的，按计划执行",
            "开始执行",
            "确认执行",
            "执行当前计划",
            "proceed",
            "go ahead",
        ).forEach { phrase ->
            assertTrue("Expected explicit continuation for: $phrase", WorkflowContinuationCheck.isExplicit(phrase))
        }
        listOf(
            "先说明目前进度",
            "帮我审计代码",
            "先列个计划，不要执行",
        ).forEach { phrase ->
            assertFalse("Expected non-continuation for: $phrase", WorkflowContinuationCheck.isExplicit(phrase))
        }
    }

    @Test
    fun runBudgetConfirmationHonorsAutoEscalatedGoalModeForSoftLimits() = runBlocking {
        val controller = AgentRunController()
        controller.bindExecutionIdentity(
            RunRequest(RunId("run-soft-1"), RunSource.CHAT, RunMode.CHAT, HostId("native-android")),
        )
        val policy = WorkflowRunPolicy(
            mode = RunMode.CHAT,
            runId = "run-soft-1",
            scope = scope,
            reviewOnly = false,
            allowAutoEscalation = true,
        ) { WorkflowSnapshot(scope) }
        assertTrue(policy.escalateFromChat(RunMode.GOAL))
        controller.workflowPolicy = policy

        val allowed = RunBudgetConfirmation.awaitSoftSuspend(
            controller = controller,
            limit = SoftRunBudgetLimit(RunBudgetDimension.ROUNDS, observed = 10L, softLimit = 10L, hardLimit = 30L),
        )
        assertTrue("Auto-escalated GOAL run must pass soft limit within its finite hard envelope", allowed)
    }

    @Test
    fun latexFormatterRespectsCommandBoundariesEscapedBracesAndLinebreaks() {
        assertEquals("⊤", LatexToUnicodeFormatter.format("""\top"""))
        assertEquals("x", LatexToUnicodeFormatter.format("""\pmatrix x"""))
        assertEquals("a + b", LatexToUnicodeFormatter.format("""\inner a + \length b"""))
        assertEquals("∈₀", LatexToUnicodeFormatter.format("""\in_0"""))
        assertEquals("set {a, b}", LatexToUnicodeFormatter.format("""\text{set \{a, b\}}"""))
        assertEquals("a α", LatexToUnicodeFormatter.format("""a\\\alpha"""))
        assertEquals("√(8)", LatexToUnicodeFormatter.format("""\sqrt[3]{8}"""))
        assertEquals("(1)/(2)", LatexToUnicodeFormatter.format("""\textbackslash \frac{1}{2}"""))
        assertEquals("x²n", LatexToUnicodeFormatter.format("""x^{2}n"""))
        assertEquals("a₁x", LatexToUnicodeFormatter.format("""a_{1}x"""))
        assertEquals("x²ⁿ⁺¹n", LatexToUnicodeFormatter.format("""x^{2n+1}n"""))
        assertEquals("aᵢ₊₁x", LatexToUnicodeFormatter.format("""a_{i+1}x"""))
        assertEquals("10⁻³", LatexToUnicodeFormatter.format("""10^{-3}"""))
        assertEquals("10⁻³", LatexToUnicodeFormatter.format("""10^-3"""))
        assertEquals("x²n", LatexToUnicodeFormatter.format("""x^2n"""))
        assertEquals("H₂x", LatexToUnicodeFormatter.format("""\mathrm{H}_2\mathrm{x}"""))
    }

    @Test
    fun resumeInputPreservesCodeAuditToolsInPlanAndGoalModesWithoutParsingRequestIdAsPrompt() {
        val resumeReq = AgentRuntimeWire.RunRequest(
            runId = "input-resume-plan-1",
            prompt = "input-ffprobe-ffmpeg-request-id",
            config = fixtureConfig(terminalTools = true),
            images = emptyList(),
            operation = AgentRuntimeWire.OP_RESUME_INPUT,
        )
        for (mode in listOf(RunMode.PLAN, RunMode.GOAL)) {
            val tools = RunToolSelection.computeInitialToolIds(
                request = resumeReq,
                mode = mode,
                hasWorkflowPolicy = true,
                allowAutoEscalation = false,
                hasWorkflowScope = true,
                hasMeeting = false,
                hasUiPayload = true,
                hasRecoveredInput = true,
                hasRoleplay = false,
                hasProject = false,
                hasInstalledSkills = false,
                memoryEnabled = false,
                hasMemoryScopes = false,
                trustedMemoryTurn = false,
            )
            assertTrue("read_file missing in $mode OP_RESUME_INPUT", "read_file" in tools)
            assertTrue("list_directory missing in $mode OP_RESUME_INPUT", "list_directory" in tools)
            assertTrue("grep_files missing in $mode OP_RESUME_INPUT", "grep_files" in tools)
            assertTrue("glob_files missing in $mode OP_RESUME_INPUT", "glob_files" in tools)
            assertTrue("stat_file missing in $mode OP_RESUME_INPUT", "stat_file" in tools)
            assertFalse("requestId must not be parsed as media prompt", "terminal" in tools)
        }
    }

    @Test
    fun workflowNormalizerHandlesEdgeCasesInUserInputPlanAndGoalArguments() {
        val inputSchema = NexoToolDescriptors.schemas.getValue("request_user_input")
        val planSchema = NexoToolDescriptors.schemas.getValue("plan_manage")
        val goalSchema = NexoToolDescriptors.schemas.getValue("goal_manage")

        // Mixed explicit/implicit/duplicate option IDs, blank string options, duplicate question IDs,
        // empty options single-select fallback, and out-of-range min_selections cleanup.
        val edgeInputCall = AgentToolProtocol.ToolCall(
            id = "u-edge-1",
            name = "request_user_input",
            argumentsJson = JSONObject().put(
                "questions",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("question", "要审计哪几个部分？")
                            .put("kind", "multiple")
                            .put("min_selections", 5)
                            .put(
                                "options",
                                JSONArray()
                                    .put("  ")
                                    .put("计划模式")
                                    .put(JSONObject().put("id", "opt_1").put("label", "目标模式"))
                                    .put(JSONObject().put("id", "opt_1").put("label", "插件沙箱")),
                            ),
                    )
                    .put(
                        JSONObject()
                            .put("id", "q1")
                            .put("question", "自定义补充说明")
                            .put("kind", "single")
                            .put("options", JSONArray().put("   ")),
                    )
                    .put(
                        JSONObject()
                            .put("question", "自由输入路径")
                            .put("kind", "text")
                            .put("min_selections", 1)
                            .put("max_selections", 2),
                    ),
            ).toString(),
        )
        val normInput = JSONObject(RunToolArguments.normalizeWorkflowToolCall(edgeInputCall).argumentsJson)
        NexoControlSchema.validate(inputSchema, normInput)
        val parsed = RunInputForms.parse(normInput)
        assertEquals(3, parsed.size)
        assertEquals(3, parsed.map { it.id }.distinct().size)
        assertEquals(3, parsed[0].options.size)
        assertEquals(3, parsed[0].options.map { it.id }.distinct().size)
        assertEquals(3, parsed[0].minSelections)
        assertEquals("q1", parsed[1].id)
        assertTrue(parsed[1].options.isEmpty())
        assertTrue(parsed[1].allowOther)
        assertEquals("text", parsed[2].kind)
        assertEquals(0, parsed[2].minSelections)

        // Uppercase plan_manage progress action & status (without steps array)
        val planProgress = AgentToolProtocol.ToolCall(
            id = "p-edge-1",
            name = "plan_manage",
            argumentsJson = JSONObject()
                .put("action", "PROGRESS")
                .put("step_id", "s1")
                .put("status", "RUNNING")
                .put("expected_revision", 1)
                .toString(),
        )
        val normPlan = JSONObject(RunToolArguments.normalizeWorkflowToolCall(planProgress).argumentsJson)
        NexoControlSchema.validate(planSchema, normPlan)
        assertEquals("progress", normPlan.getString("action"))
        assertEquals("running", normPlan.getString("status"))

        // Invalid action="RUNNING" must remain rejected by strict schema
        val badPlanAction = AgentToolProtocol.ToolCall(
            id = "p-edge-bad",
            name = "plan_manage",
            argumentsJson = JSONObject().put("action", "RUNNING").put("step_id", "s1").toString(),
        )
        val normBadPlan = JSONObject(RunToolArguments.normalizeWorkflowToolCall(badPlanAction).argumentsJson)
        assertThrows(Exception::class.java) { NexoControlSchema.validate(planSchema, normBadPlan) }

        // Uppercase goal_manage action & transition
        val goalTrans = AgentToolProtocol.ToolCall(
            id = "g-edge-1",
            name = "goal_manage",
            argumentsJson = JSONObject()
                .put("action", "TRANSITION")
                .put("goal_id", "g-1")
                .put("transition", "START_RUNNING")
                .toString(),
        )
        val normGoal = JSONObject(RunToolArguments.normalizeWorkflowToolCall(goalTrans).argumentsJson)
        NexoControlSchema.validate(goalSchema, normGoal)
        assertEquals("transition", normGoal.getString("action"))
        assertEquals("start_running", normGoal.getString("transition"))
    }

    @Test
    fun approvalResumeFromRecoveredInputTransitionsToChatWithoutFakeUserTurnAndPreservesOnDeviceOnly() = runBlocking {
        val rawRunId = "input-resume-apr-99"
        val canonicalRunId = NexoRunMapper.canonicalRunId(rawRunId)
        val recoveredHistory = listOf(
            ConversationMessage(role = "user", content = "帮我修改配置"),
            ConversationMessage(
                role = "assistant",
                content = "",
                toolCallsJson = JSONArray().put(
                    JSONObject()
                        .put("id", "tc-input-1")
                        .put("type", "function")
                        .put("function", JSONObject().put("name", "request_user_input").put("arguments", "{\"question\":\"确认路径\"}")),
                ).toString(),
            ),
            ConversationMessage(
                role = "tool",
                toolCallId = "tc-input-1",
                content = """{"ok":true,"status":"answered","answer":"config.json"}""",
            ),
        )
        val originalRequest = AgentRuntimeWire.RunRequest(
            runId = rawRunId,
            prompt = "input-req-99",
            config = fixtureConfig(),
            images = emptyList(),
            history = recoveredHistory,
            handoff = AgentRuntimeWire.EntryHandoff(
                id = "h-resume-99",
                source = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                payload = AgentUiHandoffPayload(conversationId = scope, workflowMode = "PLAN").toJson(),
            ),
            operation = AgentRuntimeWire.OP_RESUME_INPUT,
        )
        val approvalId = "apr-rec-in-87654321"
        val pendingReq = PendingApprovalRequest(
            approvalId = approvalId,
            runId = canonicalRunId,
            toolName = "write_file",
            origin = "local_user",
            riskClass = "standard_write",
            summaryJson = "{}",
            toolCallId = "tc-write-1",
            argumentsDigest = "b".repeat(64),
            createdAtMs = 2_000L,
            expiresAtMs = 999_999_999_999L,
        )
        val execStore = NexoExecutionStore.get(context)
        val controller = AgentRunController().apply { requireOnDeviceProcessing() }
        val recorder = NexoExecutionRecorder(
            execStore,
            RunRequest(canonicalRunId, RunSource.CHAT, RunMode.PLAN, HostId("native-android"), sessionId = SessionId(scope)),
        )
        recorder.bindController(controller)
        recorder.start()
        recorder.suspendForApproval(pending = pendingReq, transcript = emptyList(), context = null)

        PendingApprovalInboxRepository(context).enqueue(
            PendingApprovalItem(
                approvalId = approvalId,
                runId = canonicalRunId.value,
                toolName = "write_file",
                origin = PolicyOrigin.LOCAL_USER,
                risk = PolicyRisk.STANDARD_WRITE,
                status = PendingApprovalStatus.PENDING,
                title = "写入文件",
                who = "本地对话任务",
                what = "write_file",
                target = "config.json",
                reason = "确认写入",
                redLine = null,
                allowForThisRunOption = true,
                learnable = false,
                reasonCode = "MANUAL_MODE_CONFIRM",
                toolCallId = "tc-write-1",
                argumentsDigest = "b".repeat(64),
                createdAtMs = 2_000L,
                expiresAtMs = System.currentTimeMillis() + 3_600_000L,
            ),
        )
        val suspendedMap = ConcurrentHashMap<String, AgentRuntimeWire.RunRequest>().apply {
            put(rawRunId, originalRequest)
        }
        var capturedResumed: AgentRuntimeWire.RunRequest? = null
        assertTrue(PendingApprovalInboxRepository(context).resolve(approvalId, true) is
            PendingApprovalInboxRepository.ResolutionOutcome.Resolved)
        val handled = RuntimeApprovalSuspensions(
            RuntimeConfigRepository::oauthRuntimeConfigFor, suspendedMap,
        ).handleApprovalDecision(
            context = context,
            payload = AgentRuntimeWire.ApprovalDecisionPayload(
                runId = rawRunId,
                approvalId = approvalId,
                approved = true,
                scope = ApprovalGrantScope.ONCE,
            ),
            startResumedRun = {
                capturedResumed = it
                true
            },
        )
        assertTrue(handled)
        val resumed = requireNotNull(capturedResumed)
        assertEquals(AgentRuntimeWire.OP_CHAT, resumed.operation)
        assertTrue(resumed.resumeFromApproval)
        assertEquals("", resumed.prompt)
        assertTrue("Checkpoint on_device_only lock must survive approval suspension", resumed.onDeviceOnly)
        assertTrue(
            "Recovered input requestId must never be injected as a fake user message",
            resumed.history.none { it.role == "user" && it.content == "input-req-99" },
        )
        assertTrue(resumed.history.any { it.role == "tool" && it.toolCallId == "tc-input-1" })
        SuspendedRunRequestStore.delete(context, canonicalRunId.value)
    }
}
