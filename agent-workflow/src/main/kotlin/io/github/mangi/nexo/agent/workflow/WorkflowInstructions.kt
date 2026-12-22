package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.run.workflow.WorkflowInstructions as AgentRunWorkflowInstructions

object WorkflowInstructions {
    fun forRun(
        policy: WorkflowRunPolicyEngine,
        state: WorkflowSnapshot,
        approved: PlanDocument?,
        waiting: String?,
        toolsSupported: Boolean = true,
    ): String = AgentRunWorkflowInstructions.forRun(
        mode = policy.mode,
        reviewOnly = policy.reviewOnly,
        planReviewStage = policy.isPlanReviewStage(),
        approved = approved,
        waiting = waiting,
        toolsSupported = toolsSupported,
        goalObjective = state.goal?.objective,
        goalConstraints = state.goal?.constraints.orEmpty(),
        completionCriteria = state.goal?.completionCriteria.orEmpty(),
        checkpoint = if (policy.mode == RunMode.GOAL) state.plan else state.checklist,
    )
}
