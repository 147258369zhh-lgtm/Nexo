package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.GoalSpec
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.PlanId
import io.github.zhh_lgtm.nexo.kernel.api.PlanStep
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.SessionId
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowInstructionsBridgeTest {
    @Test
    fun planPolicyAndApprovedProposalReachTheAgentRunInstructionBuilder() {
        val scope = "instruction-bridge"
        val policy = WorkflowRunPolicy(
            mode = RunMode.PLAN,
            runId = "run-instruction-bridge",
            scope = scope,
            reviewOnly = false,
            requirePlanReview = true,
            snapshot = { WorkflowSnapshot(scope) },
        )
        val review = WorkflowInstructions.forRun(policy, WorkflowSnapshot(scope), approved = null, waiting = null)
        assertTrue(review.contains("只读规划期"))

        val step = PlanStep("s1", "检查现状", "读取模块", verification = "记录边界", reversible = true)
        val approved = PlanDocument(
            planId = PlanId("plan-bridge"),
            goalId = null,
            revision = 1,
            steps = listOf(step),
            proposal = "拆分提案",
            originalRequest = "完成拆分",
        )
        policy.grantPlan(approved)
        val execution = WorkflowInstructions.forRun(policy, WorkflowSnapshot(scope), approved, waiting = null)

        assertTrue(execution.contains("已获批执行期"))
        assertTrue(execution.contains("已批方案：\n拆分提案"))
        assertTrue(execution.contains("s1 检查现状：读取模块"))
    }

    @Test
    fun goalSnapshotFieldsAndWaitingStateReachTheAgentRunInstructionBuilder() {
        val scope = "goal-instruction-bridge"
        val goal = GoalSpec(
            goalId = GoalId("goal-bridge"),
            sessionId = SessionId(scope),
            objective = "完成 Agent 模块拆分",
            constraints = listOf("保持界面不变"),
            completionCriteria = listOf("模块测试通过", "架构门禁通过"),
            state = GoalState.RUNNING,
        )
        val snapshot = WorkflowSnapshot(scope, goal = goal)
        val policy = WorkflowRunPolicy(RunMode.GOAL, "run-goal-bridge", scope, reviewOnly = false) { snapshot }
        val instruction = WorkflowInstructions.forRun(policy, snapshot, approved = null, waiting = null)

        assertTrue(instruction.contains("目标：完成 Agent 模块拆分"))
        assertTrue(instruction.contains("约束：\n保持界面不变"))
        assertTrue(instruction.contains("验收条件：\n- 模块测试通过\n- 架构门禁通过"))

        val waiting = WorkflowInstructions.forRun(policy, snapshot, approved = null, waiting = "等待输入")
        assertTrue(waiting.startsWith("本轮只读。等待输入"))
    }
}
