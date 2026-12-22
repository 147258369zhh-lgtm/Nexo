package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkflowDecisionLifecycleTest {
    @get:Rule val folder = TemporaryFolder()
    private val scope = "decision-test"
    private val store by lazy { WorkflowStoreEngine(folder.root) }
    private fun saved() = store.executionSnapshot(scope)

    @Test
    fun goalStartsDirectlyAndBudgetPausePreservesWorkUntilOwnerRaisesLimit() = runBlocking {
        val owner = policy("confirmed", resume = true)
        coordinator(owner, "/goal 验证报告\n- 阅读报告\n- 核对结果").prepareCore(null, false)
        val active = checkNotNull(saved().goal)
        assertEquals(GoalState.RUNNING, active.state)
        assertEquals(listOf("阅读报告", "核对结果"), active.completionCriteria)
        assertTrue(owner.ownsActiveGoal(active))
        val steps = JSONArray().put(JSONObject().put("title", "核查报告").put("id", "verify").put("effect", "READ"))
        val created = store.checklistManage(scope, JSONObject().put("action", "set").put("steps", steps), owner)
        assertTrue(created.toString(), created.getBoolean("ok"))

        store.interrupt(owner, "累计预算到限", budget = true, input = false)
        val paused = saved()
        assertEquals(GoalState.BUDGET_PAUSED, paused.goal?.state)
        val premature = policy("before-increase", resume = true)
        coordinator(premature, "继续目标").prepareCore(command(paused, RunMode.GOAL), false)
        assertTrue(premature.isBlocked())
        assertEquals(paused, saved())

        val limits = GoalBudgetLimits.from(active.budget)
        val raised = limits.copy(rounds = limits.rounds + 1)
        store.editOwnerGoal(scope, OwnerGoalEdit(active.goalId, active.revision, active.budget,
            active.objective, active.completionCriteria, raised))
        val revised = saved()
        assertEquals(GoalState.PAUSED, revised.goal?.state)
        assertEquals(raised.rounds, revised.goal?.budget?.hardRounds)
        assertEquals(paused.plan, revised.plan)

        val resumed = policy("after-increase", resume = true)
        coordinator(resumed, "继续目标").prepareCore(command(revised, RunMode.GOAL), false)
        val latest = WorkflowStoreEngine(folder.root).executionSnapshot(scope)
        assertEquals(GoalState.RUNNING, latest.goal?.state)
        assertEquals(active.goalId, latest.goal?.goalId)
        assertEquals(resumed.runId, latest.goal?.executionRunId)
        assertEquals(resumed.runId, latest.plan?.executionRunId)
        assertEquals(paused.plan?.steps, latest.plan?.steps)
        assertEquals(paused.plan?.progress, latest.plan?.progress)
    }

    @Test
    fun inputAndApprovalReplaySaveAReviewablePlanAndOnlyRestoreExecutionAfterAdoption() = runBlocking {
        val input = policy("input", RunMode.PLAN, resume = true, review = true)
        store.resumeChecklistInput(input, "original")
        coordinator(input, "范围为全部报告").prepareCore(null, true)
        input.afterReply("## 可执行计划\n1. 整理报告\n核验：汇总包含全部报告\n2. 检查汇总\n核验：核验汇总与原报告一致")
        val proposal = checkNotNull(saved().checklist)
        assertEquals(listOf("整理报告", "检查汇总"), proposal.steps.map { it.title })
        assertTrue(proposal.reviewOnly)

        val approval = policy("approval", RunMode.PLAN, resume = true, review = true)
        store.resumeApprovalCheckpoint(approval, setOf(input.runId))
        coordinator(approval, "补充计划").prepareCore(null, true)
        assertTrue(approval.isPlanReviewStage())
        val revisedText = "## 可执行计划\n1. 整理全部报告\n核验：汇总包含全部报告\n2. 检查汇总\n核验：核验汇总与原报告一致"
        approval.afterReply(revisedText)
        val revised = checkNotNull(saved().checklist)
        assertTrue(revised.reviewOnly)
        assertTrue(revised.revision > proposal.revision)
        assertEquals(revisedText, revised.proposal)

        val adopt = policy("button", RunMode.PLAN, resume = true)
        coordinator(adopt, "按此计划执行").prepareCore(command(saved(), RunMode.PLAN), false)
        assertFalse(checkNotNull(saved().checklist).reviewOnly)
        val recovery = policy("recovery", RunMode.PLAN, resume = true, review = true)
        store.resumeChecklistInput(recovery, adopt.runId)
        coordinator(recovery, "已回答").prepareCore(null, true)
        assertFalse(recovery.isPlanReviewStage())
        val adopted = saved().checklist
        recovery.afterReply("已继续")
        assertEquals(adopted, saved().checklist)
    }

    @Test
    fun proseDoesNotBecomeAPlanAndGoalCannotFinishWithoutEvidence() = runBlocking {
        val review = policy("review", RunMode.PLAN, resume = true, review = true)
        coordinator(review, "规划任务").prepareCore(null, false)
        review.afterReply("1. 无法执行此请求\n2. 建议先了解风险")
        assertNull(saved().checklist)

        val owner = startGoal()
        val result = store.goalManage(scope, JSONObject().put("action", "finish").put("summary", "已完成"), policy = owner)
        assertFalse(result.getBoolean("ok"))
        assertEquals(GoalState.RUNNING, saved().goal?.state)
        val first = checkNotNull(owner.afterReply("已经完成"))
        assertTrue(first.contains("plan_manage(action=\"set\""))
        assertTrue(first.contains("criteria_evidence"))
        assertEquals(GoalState.RUNNING, saved().goal?.state)
        owner.observeTool(WorkflowToolObservation("status", 1, "goal_manage", true))
        owner.observeTool(WorkflowToolObservation("failed", 2, "file_read", false))
        assertNotNull(owner.afterReply("已完成"))
        assertNull(owner.afterReply("第三轮仍无进展"))
        assertNull(owner.afterReply("暂停后不得继续"))
        assertEquals(GoalState.PAUSED, saved().goal?.state)
        assertTrue(checkNotNull(owner.finalNote).contains("无新的可核验工具结果"))
    }

    @Test
    fun goalIgnoresIndependentReviewInBothInstructionsAndContinuation() = runBlocking {
        val review = policy("review", RunMode.PLAN, review = true)
        coordinator(review, "规划独立事项").prepareCore(null, false)
        review.afterReply("## 可执行计划\n1. 检查独立事项\n核验：列出所有独立事项")
        val independent = checkNotNull(saved().checklist)
        val owner = startGoal()
        assertFalse(checkNotNull(owner.instruction()).contains("检查独立事项"))
        val next = checkNotNull(owner.afterReply(""))
        assertFalse(next.contains("检查独立事项"))
        assertTrue(next.contains("plan_manage(action=\"set\""))
        assertEquals(independent, saved().checklist)
    }

    @Test
    fun completedStepsStillNeedMatchingEvidenceBeforeTheGoalCanFinish() = runBlocking {
        val owner = startGoal()
        setStep(owner, "done")
        val next = checkNotNull(owner.afterReply("已核对"))
        assertTrue(next.contains("criteria_evidence"))
        assertFalse(next.contains("action=\"set\""))
        owner.observeTool(WorkflowToolObservation("read", 1, "file_read", true))
        val entry = JSONObject().put("criterion", "报告内容已核对")
            .put("evidence", JSONArray().put(checkNotNull(owner.receiptLabel("read"))))
        val finish = JSONObject().put("action", "finish").put("summary", "核对通过")
            .put("criteria_evidence", JSONArray().put(entry))
        val result = store.goalManage(scope, finish, policy = owner)
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertNull(owner.afterReply("完成"))
        assertNull(owner.finalNote)
        assertEquals(GoalState.COMPLETED, saved().goal?.state)
    }

    @Test
    fun newReceiptsAllowContinuedPromptsBeyondTwoRounds() = runBlocking {
        val owner = startGoal()
        setStep(owner, "pending")
        assertTrue(checkNotNull(owner.afterReply("开始")).contains("读取报告"))
        owner.observeTool(WorkflowToolObservation("read", 1, "file_read", true))
        assertTrue(checkNotNull(owner.afterReply("已读")).contains("update_step"))
        owner.observeTool(WorkflowToolObservation("check", 2, "file_read", true))
        assertNotNull(owner.afterReply("待核验"))
        assertEquals(GoalState.RUNNING, saved().goal?.state)
    }

    @Test
    fun entirelyBlockedWorkPausesWithAReasonWithoutRetrying() = runBlocking {
        val owner = startGoal()
        setStep(owner, "blocked")
        assertNull(owner.afterReply("缺少文件"))
        assertEquals(GoalState.PAUSED, saved().goal?.state)
        assertTrue(checkNotNull(owner.finalNote).contains("受阻"))
    }

    @Test
    fun unsupportedToolsPauseWithAVisibleReason() = runBlocking {
        val owner = startGoal(toolsSupported = false)
        assertNull(owner.afterReply("开始"))
        assertEquals(GoalState.PAUSED, saved().goal?.state)
        assertTrue(checkNotNull(owner.finalNote).contains("无法调用工具"))
    }

    @Test
    fun singleSentenceGoalStartsAndStructuredProposalWaitsForReview() = runBlocking {
        val goalOwner = policy("single")
        coordinator(goalOwner, "/goal 核对报告").prepareCore(null, false)
        assertEquals(GoalState.RUNNING, saved().goal?.state)
        assertEquals(listOf("核对报告"), saved().goal?.completionCriteria)
        assertEquals(goalOwner.runId, saved().goal?.executionRunId)

        val review = policy("proposal", RunMode.PLAN, review = true)
        val coordinator = coordinator(review, "整理报告")
        coordinator.prepareCore(null, false)
        val args = JSONObject().put("action", "propose").put("title", "整理计划")
            .put("summary", "整理报告").put("steps", JSONArray().put(
                JSONObject().put("title", "检查报告").put("verification", "列出所有报告"),
            ))
        assertTrue(review.allows("plan_manage", EffectClass.REVERSIBLE_WRITE, args))
        assertTrue(store.checklistManage(scope, args, review).getBoolean("ok"))
        val plan = checkNotNull(saved().checklist)
        assertTrue(plan.reviewOnly)
        assertEquals("整理报告", plan.originalRequest)
        coordinator.afterReply("已提交计划")
        assertEquals(plan, saved().checklist)
    }

    private suspend fun startGoal(toolsSupported: Boolean = true): WorkflowRunPolicyEngine {
        coordinator(policy("goal-draft"), "/goal 核对报告\n- 报告内容已核对").prepareCore(null, false)
        val owner = policy("goal-owner", resume = true)
        coordinator(owner, "确认启动", toolsSupported).prepareCore(command(saved(), RunMode.GOAL), false)
        return owner
    }

    private fun setStep(owner: WorkflowRunPolicyEngine, status: String) {
        val step = JSONObject().put("title", "读取报告").put("status", status)
        val args = JSONObject().put("action", "set").put("steps", JSONArray().put(step))
        val result = store.checklistManage(scope, args, owner)
        assertTrue(result.toString(), result.getBoolean("ok"))
    }

    private fun policy(id: String, mode: RunMode = RunMode.GOAL, resume: Boolean = false, review: Boolean = false) =
        WorkflowRunPolicyEngine(mode, id, scope, reviewOnly = false, resumeAllowed = resume,
            requirePlanReview = review, snapshot = ::saved, readOnlyPolicy = readOnlyPolicy)

    private fun command(expected: WorkflowSnapshot, target: RunMode) = object : WorkflowCommandMatcher {
        override val mode = target
        override fun matches(snapshot: WorkflowSnapshot) = snapshot == expected
    }

    private fun coordinator(owner: WorkflowRunPolicyEngine, request: String, toolsSupported: Boolean = true) =
        WorkflowCoordinatorCore(store, owner, request, toolsSupported, object : WorkflowCoordinatorHost {
            override fun verifyPolicyAttached(policy: WorkflowRunPolicyEngine) = check(policy === owner)
            override fun throwIfStopped() = Unit
            override fun isCancellationThrowable(error: Throwable) = error is java.util.concurrent.CancellationException
            override fun trace(runId: String, round: Int, event: String, tool: String, code: String, count: Int) = Unit

            override suspend fun coordinateTool(
                scope: String, tool: String, args: JSONObject, proposal: ReviewedProposal?,
            ): JSONObject {
                check(owner.allows(tool, EffectClass.REVERSIBLE_WRITE, args))
                return when (tool) {
                    "goal_manage" -> store.goalManage(scope, args, policy = owner)
                    "plan_manage" -> store.checklistManage(scope, args, owner, proposal)
                    else -> error("Unexpected tool $tool")
                }
            }
        })

    private val readOnlyPolicy = object : WorkflowToolReadOnlyPolicy {
        override val workflowReadActions = setOf("status", "revision")
        override fun isVisibleInReadOnlyStage(
            toolId: String, descriptor: ToolDescriptor?, allowWorkflowTools: Boolean, allowSubagent: Boolean,
        ) = toolId == "file_read"

        override fun isProvenReadOnlyCall(
            toolId: String, arguments: JSONObject, descriptor: ToolDescriptor?, allowFixedTerminalRead: Boolean,
        ) = toolId == "file_read"
    }
}
