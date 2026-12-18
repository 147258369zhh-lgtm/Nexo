package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType

enum class RunApprovalPhase { REQUESTED, APPROVED, REJECTED, TIMED_OUT, CANCELLED, FAILED }

data class RunApprovalChange(val id: String, val toolName: String, val phase: RunApprovalPhase)

enum class RunInputPhase { REQUESTED, ANSWERED, DECLINED, CANCELLED, TIMED_OUT }

data class RunInputChange(val id: String, val phase: RunInputPhase, val payloadRef: String)

data class RunWorkflowChange(
    val id: String,
    val type: RunEventType,
    val toolName: String,
    val payloadRef: String? = null,
    val budgetLimit: RunBudget? = null,
    val goalId: GoalId? = null,
) {
    init {
        require(toolName in setOf("goal_manage", "plan_manage", "notepad_manage"))
        require((budgetLimit == null) == (goalId == null))
        require(budgetLimit == null || type == RunEventType.GOAL_UPDATED)
        require(
            type in setOf(
                RunEventType.WORKFLOW_UPDATE_STARTED,
                RunEventType.WORKFLOW_UPDATE_FAILED,
                RunEventType.GOAL_UPDATED,
                RunEventType.PLAN_UPDATED,
                RunEventType.NOTEPAD_UPDATED,
            ),
        )
    }
}
