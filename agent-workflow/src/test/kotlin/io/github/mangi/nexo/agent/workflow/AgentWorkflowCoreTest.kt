package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentWorkflowCoreTest {
    private val stubReadOnlyPolicy = object : WorkflowToolReadOnlyPolicy {
        override val workflowReadActions: Set<String> = setOf("", "status", "read", "revision")

        override fun isVisibleInReadOnlyStage(
            toolId: String,
            descriptor: ToolDescriptor?,
            allowWorkflowTools: Boolean,
            allowSubagent: Boolean,
        ): Boolean = toolId == "file_read" || (allowWorkflowTools && toolId == "plan_manage") || (allowSubagent && toolId == "subagent")

        override fun isProvenReadOnlyCall(
            toolId: String,
            arguments: JSONObject,
            descriptor: ToolDescriptor?,
            allowFixedTerminalRead: Boolean,
        ): Boolean = toolId == "file_read"
    }

    @Test
    fun workflowIntentRoutesExplicitSlashCommandsWithoutHijackingChat() {
        val dir = Files.createTempDirectory("wf-intent").toFile()
        val store = WorkflowStoreEngine(dir)
        assertEquals(RunMode.CHAT, WorkflowIntent.route(WorkflowMode.CHAT, "帮我重构这个模块") { store.snapshot("s1") })
        assertEquals(RunMode.PLAN, WorkflowIntent.route(WorkflowMode.CHAT, "/plan 先给方案") { store.snapshot("s1") })
        assertEquals(RunMode.GOAL, WorkflowIntent.route(WorkflowMode.CHAT, "/goal 跑通全部测试") { store.snapshot("s1") })
        assertEquals(RunMode.SIMPLE, WorkflowIntent.route(WorkflowMode.SIMPLE, "/goal 不应覆盖简洁模式") { store.snapshot("s1") })
        assertTrue(WorkflowIntent.stopRequested("请暂停当前任务"))
        assertTrue(WorkflowIntent.reviewOnly("先别执行，只看方案"))
    }

    @Test
    fun workflowRevisionStoreContentAddressesAndRejectsScopeMismatch() {
        val dir = Files.createTempDirectory("wf-rev").toFile()
        val revisions = WorkflowRevisionStore(dir)
        val ref = revisions.save("scope-a", "plan", JSONObject().put("revision", 1).put("steps", JSONArray()))
        assertTrue(ref.startsWith("nexo-workflow://"))
        assertEquals(1, revisions.read("scope-a", "plan", ref).getInt("revision"))
        val mismatch = runCatching { revisions.read("scope-b", "plan", ref) }.exceptionOrNull()
        assertEquals("WORKFLOW_REVISION_SCOPE_MISMATCH", mismatch?.message)
    }

    @Test
    fun stalePlanReplacementMergesWithoutDiscardingNewerSteps() {
        val store = WorkflowStoreEngine(Files.createTempDirectory("wf-merge").toFile())
        fun replace(revision: Long, vararg titles: String): JSONObject = store.planManage(
            "scope",
            JSONObject().put("action", "replace").put("expected_revision", revision)
                .put("steps", JSONArray(titles.toList())),
        )
        assertTrue(replace(0, "first").getBoolean("ok"))
        assertTrue(replace(1, "first", "second").getBoolean("ok"))
        assertTrue(replace(1, "first", "second", "third").getBoolean("ok"))
        assertEquals(listOf("first", "second", "third"), store.executionSnapshot("scope").plan?.steps?.map { it.title })
    }

    @Test
    fun workflowStoreEngineAndPolicyEnforcePlanReviewReadOnlyAndGoalLifecycle() {
        val dir = Files.createTempDirectory("wf-store").toFile()
        val store = WorkflowStoreEngine(dir)
        val scope = "conv-1"

        val planPolicy = WorkflowRunPolicyEngine(
            mode = RunMode.PLAN,
            runId = "run-plan-1",
            scope = scope,
            reviewOnly = false,
            requirePlanReview = true,
            snapshot = { store.executionSnapshot(scope) },
            readOnlyPolicy = stubReadOnlyPolicy,
        )
        assertTrue(planPolicy.isPlanReviewStage())
        assertTrue(planPolicy.visible("file_read", EffectClass.READ))
        assertFalse(planPolicy.visible("terminal", EffectClass.HIGH_RISK))
        assertTrue(planPolicy.allows("plan_manage", EffectClass.REVERSIBLE_WRITE, JSONObject().put("action", "set")))
        assertFalse(planPolicy.allows("terminal", EffectClass.HIGH_RISK, JSONObject()))

        val goalPolicy = WorkflowRunPolicyEngine(
            mode = RunMode.GOAL,
            runId = "run-goal-1",
            scope = scope,
            reviewOnly = false,
            snapshot = { store.executionSnapshot(scope) },
            readOnlyPolicy = stubReadOnlyPolicy,
        )
        val created = store.goalManage(
            scope,
            JSONObject()
                .put("action", "create")
                .put("objective", "完成模块拆分")
                .put("completion_criteria", JSONArray().put("单测通过"))
                .put("start_immediately", true),
            policy = goalPolicy,
        )
        assertTrue(created.getBoolean("ok"))
        assertEquals(GoalState.RUNNING, store.executionSnapshot(scope).goal?.state)

        val paused = store.goalManage(scope, JSONObject().put("action", "pause").put("reason", "等待确认"), policy = goalPolicy)
        assertTrue(paused.getBoolean("ok"))
        assertEquals(GoalState.PAUSED, store.executionSnapshot(scope).goal?.state)
        assertTrue(WorkflowToolMutationRules.workflowPausedAllows("goal_manage", "transition", JSONObject().put("transition", "resume")))
        assertFalse(WorkflowToolMutationRules.workflowPausedAllows("plan_manage", "progress", JSONObject()))
    }
}
