package io.github.mangi.nexo.agent.workflow

import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.control.NexoControlCapabilityInfo
import io.github.mangi.nexo.agent.control.NexoControlDanger
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.withIncreasedGoalBudget
import org.json.JSONObject
import java.util.UUID

/** Issued only after the owning Run's selected approval policy admits the exact budget change. */
internal class ApprovedGoalBudgetIncrease private constructor(
    override val scope: String,
    override val stateHash: String,
    override val goalId: GoalId,
    override val before: RunBudget,
    override val after: RunBudget,
    val approvalRunId: RunId,
    val capabilityId: String,
) : GoalBudgetIncreaseApproval {
    companion object {
        suspend fun await(
            store: GoalPlanNotepadStore,
            scope: String,
            arguments: JSONObject,
            controller: AgentRunController,
        ): ApprovedGoalBudgetIncrease {
            val snapshot = store.executionSnapshot(scope)
            val goal = snapshot.goal ?: error("GOAL_NOT_FOUND")
            require(goal.goalId.value == arguments.getString("goal_id")) { "GOAL_SCOPE_MISMATCH" }
            check(goal.state !in setOf(GoalState.COMPLETED, GoalState.CANCELLED, GoalState.FAILED)) { "GOAL_ALREADY_TERMINAL" }
            val run = checkNotNull(controller.executionIdentity) { "RUN_CONTEXT_REQUIRED" }
            check(run.parentRunId == null && run.source in setOf(RunSource.CHAT, RunSource.GOAL)) {
                "BUDGET_OWNER_DECISION_UNAVAILABLE"
            }
            val target = WorkflowToolMutationRules.parseBudgetIncreaseTarget(goal.budget, arguments)
            require(target != goal.budget) { "BUDGET_NOT_CHANGED" }
            goal.budget.withIncreasedGoalBudget(goal.budget, target)
            val id = "workflow.goal.budget:${UUID.randomUUID()}"
            val hash = store.fingerprint(snapshot)
            val details = JSONObject().put("目标", goal.objective.take(180))
                .put("模型请求（软/硬）", "${goal.budget.softRounds}/${goal.budget.hardRounds} → ${target.softRounds}/${target.hardRounds}")
                .put("工具调用（软/硬）", "${goal.budget.softToolCalls}/${goal.budget.hardToolCalls} → ${target.softToolCalls}/${target.hardToolCalls}")
                .put("时长（软/硬，分钟）", "${goal.budget.softDurationMs?.div(60_000)}/${goal.budget.hardDurationMs?.div(60_000)} → ${target.softDurationMs?.div(60_000)}/${target.hardDurationMs?.div(60_000)}")
                .put("费用（百万分之一 ${target.costCurrency}）", "${goal.budget.costLimitMicros ?: "未限制"} → ${target.costLimitMicros ?: "未限制"}")
                .put("累计规则", "保留已用次数、时间和费用，子任务更严格的独立限制保留")
            check(
                NexoAppControlConfirmation.awaitApproval(
                    NexoControlCapabilityInfo(
                        id = id,
                        title = "追加任务预算",
                        category = "runtime_budget",
                        summary = goal.objective,
                        danger = NexoControlDanger.CONFIRM,
                        parameters = details,
                        canRead = false,
                    ),
                    details,
                    controller = controller,
                    ownerDecisionOnly = true,
                ),
            ) { "LOCAL_APPROVAL_REJECTED" }
            return ApprovedGoalBudgetIncrease(scope, hash, goal.goalId, goal.budget, target, run.runId, id)
        }
    }
}
