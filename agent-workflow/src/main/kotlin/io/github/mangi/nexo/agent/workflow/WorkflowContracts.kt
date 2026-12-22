package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.GoalSpec
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import org.json.JSONObject

/** Issued by the local confirmation path, never deserialized from model arguments. */
data class WorkflowLocalApproval(val scopeId: String, val stateHash: String)

data class ReviewedProposal(val text: String, val request: String)

interface GoalBudgetIncreaseApproval {
    val scope: String
    val stateHash: String
    val goalId: GoalId
    val before: RunBudget
    val after: RunBudget
}

data class WorkflowToolObservation(
    val toolCallId: String,
    val round: Int,
    val name: String,
    val success: Boolean?,
    val effectUnknown: Boolean = false,
    val failureCode: String? = null,
)

interface WorkflowToolReadOnlyPolicy {
    val workflowReadActions: Set<String>

    fun isVisibleInReadOnlyStage(
        toolId: String,
        descriptor: ToolDescriptor? = null,
        allowWorkflowTools: Boolean = true,
        allowSubagent: Boolean = true,
    ): Boolean

    fun isProvenReadOnlyCall(
        toolId: String,
        arguments: JSONObject,
        descriptor: ToolDescriptor? = null,
        allowFixedTerminalRead: Boolean = false,
    ): Boolean
}

interface WorkflowPolicyCoordinator {
    val originalRequest: String
    fun instruction(): String
    suspend fun onGoalCreated(): JSONObject
    val finalNote: String? get() = null
    fun steer(text: String)
    suspend fun afterReply(reply: String): String?
    fun recordObservation(observation: WorkflowToolObservation, result: JSONObject?)
}

class WorkflowMutationCommitException(cause: Throwable) : RuntimeException("WORKFLOW_RESULT_UNRECORDED", cause)

/** The no-goal checkpoint is distinct from old records without a checkpoint. */
fun goalRevisionKey(goal: GoalSpec?): String = goal?.let { "${it.goalId.value}:${it.revision}" } ?: "none"
