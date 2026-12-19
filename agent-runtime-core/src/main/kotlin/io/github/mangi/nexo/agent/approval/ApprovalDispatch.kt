package io.github.mangi.nexo.agent.approval

import io.github.mangi.nexo.agent.runtime.LegacyRunIds
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.RunId

/** The local decision must be durable before either the gateway or the runtime consumes it. */
fun PendingApprovalItem.matchesDecision(owner: RunId, approved: Boolean, scope: ApprovalGrantScope): Boolean {
    if (LegacyRunIds.runId(runId) != owner) return false
    val decision = decidedAtMs ?: return false
    if (decision < createdAtMs || decision >= expiresAtMs) return false
    if (!approved) return status == PendingApprovalStatus.REJECTED && scope == ApprovalGrantScope.ONCE
    if (grantScope != scope) return false
    return when (scope) {
        ApprovalGrantScope.ONCE -> status == PendingApprovalStatus.APPROVED_ONCE
        ApprovalGrantScope.FOR_THIS_RUN -> status == PendingApprovalStatus.APPROVED_RUN &&
            allowForThisRunOption && redLine == null
    }
}
