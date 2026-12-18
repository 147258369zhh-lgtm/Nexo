package io.github.zhh_lgtm.nexo.run.workflow

import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.PlanId
import io.github.zhh_lgtm.nexo.kernel.api.PlanStep
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepProgress
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowInstructionsTest {
    @Test
    fun waitingRunReturnsOnlyReadOnlyStatus() {
        val instruction = instructions(mode = RunMode.GOAL, waiting = "等待用户输入")

        assertTrue(instruction.startsWith("本轮只读。等待用户输入"))
        assertFalse(instruction.contains("goal_manage"))
        assertFalse(instruction.contains("deliver_file"))
    }

    @Test
    fun planReviewAndApprovedExecutionKeepTheirDistinctInstructions() {
        val review = instructions(mode = RunMode.PLAN, planReviewStage = true)
        assertTrue(review.contains("只读规划期"))
        assertTrue(review.contains("禁止执行任何写入或副作用操作"))

        val approved = plan().copy(
            proposal = "拆分步骤",
            originalRequest = "迁移 Agent",
            progress = mapOf("s1" to PlanStepProgress(PlanStepState.RUNNING, "处理中")),
        )
        val execution = instructions(mode = RunMode.PLAN, approved = approved)
        assertTrue(execution.contains("已获批执行期"))
        assertTrue(execution.contains("原始需求：迁移 Agent"))
        assertTrue(execution.contains("已批方案：\n拆分步骤"))
        assertTrue(execution.contains("[RUNNING] s1 检查现状：读取模块"))
    }

    @Test
    fun goalInstructionsIncludeConstraintsCriteriaAndCheckpoint() {
        val instruction = instructions(
            mode = RunMode.GOAL,
            goalObjective = "完成模块拆分",
            goalConstraints = listOf("保持界面不变"),
            completionCriteria = listOf("门禁通过", "全量验收"),
            checkpoint = plan(),
        )

        assertTrue(instruction.contains("目标：完成模块拆分"))
        assertTrue(instruction.contains("约束：\n保持界面不变"))
        assertTrue(instruction.contains("验收条件：\n- 门禁通过\n- 全量验收"))
        assertTrue(instruction.contains("当前步骤检查点："))
        assertTrue(instruction.contains("goal_manage(action=\"finish\""))
    }

    @Test
    fun chatAndUnsupportedModeInstructionsRespectToolAvailability() {
        val chatWithTools = instructions(mode = RunMode.CHAT)
        assertTrue(chatWithTools.contains("3 步以上的复杂多步任务"))
        assertTrue(chatWithTools.contains("plan_manage(action=\"set\""))

        val chatWithoutTools = instructions(mode = RunMode.CHAT, toolsSupported = false)
        assertTrue(chatWithoutTools.endsWith("清晰分步回答即可。"))
        assertFalse(chatWithoutTools.contains("deliver_file"))

        assertTrue(instructions(mode = RunMode.SIMPLE).isEmpty())
    }

    private fun instructions(
        mode: RunMode,
        reviewOnly: Boolean = false,
        planReviewStage: Boolean = false,
        approved: PlanDocument? = null,
        waiting: String? = null,
        toolsSupported: Boolean = true,
        goalObjective: String? = null,
        goalConstraints: List<String> = emptyList(),
        completionCriteria: List<String> = emptyList(),
        checkpoint: PlanDocument? = null,
    ) = WorkflowInstructions.forRun(
        mode = mode,
        reviewOnly = reviewOnly,
        planReviewStage = planReviewStage,
        approved = approved,
        waiting = waiting,
        toolsSupported = toolsSupported,
        goalObjective = goalObjective,
        goalConstraints = goalConstraints,
        completionCriteria = completionCriteria,
        checkpoint = checkpoint,
    )

    private fun plan() = PlanDocument(
        planId = PlanId("plan-1"),
        goalId = GoalId("goal-1"),
        revision = 1,
        steps = listOf(
            PlanStep(
                id = "s1",
                title = "检查现状",
                description = "读取模块",
                verification = "记录边界",
                reversible = true,
            ),
        ),
    )
}
