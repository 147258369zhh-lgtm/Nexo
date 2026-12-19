package io.github.mangi.nexo.fork.tasks

import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk

/** Decisions must be checked against the durable action and claimed before dispatch. */
interface AutomationStepDecisions {
    suspend fun readDecision(call: AutomationStepApproval, ticket: String): StepDecision?
    suspend fun claim(call: AutomationStepApproval, requestedId: String?): Boolean
}

/** Dispatch ids change across restarts. Only the durable task run and exact step can own a decision. */
class AutomationStepApproval(
    val taskRunId: String,
    val stepId: String,
    val action: String,
    val argumentsDigest: String,
    private val risk: PolicyRisk,
    private val redLine: HardRedLine?,
) {
    val scopeKey: String = "$stepId:$action"

    fun matches(item: PendingApprovalItem, requestedId: String?, now: Long): Boolean {
        if (requestedId != null && requestedId != item.approvalId) return false
        if (taskRunId.isBlank() || stepId.isBlank() || action.isBlank() || argumentsDigest.isBlank()) return false
        if (item.origin != PolicyOrigin.AUTOMATION_TASK || item.runId != taskRunId ||
            item.toolCallId != stepId || item.toolName != action || item.scopeKey != scopeKey ||
            item.argumentsDigest != argumentsDigest || item.risk != risk || item.redLine != redLine
        ) return false
        val decided = item.decidedAtMs ?: return false
        if (decided !in item.createdAtMs..now || now >= item.expiresAtMs) return false
        return true
    }

    fun allows(item: PendingApprovalItem, requestedId: String?, now: Long): Boolean {
        if (!matches(item, requestedId, now)) return false
        return when (item.status) {
            PendingApprovalStatus.APPROVED_ONCE ->
                requestedId != null && item.grantScope == ApprovalGrantScope.ONCE
            PendingApprovalStatus.APPROVED_RUN ->
                item.grantScope == ApprovalGrantScope.FOR_THIS_RUN && item.allowForThisRunOption && redLine == null
            else -> false
        }
    }
}
