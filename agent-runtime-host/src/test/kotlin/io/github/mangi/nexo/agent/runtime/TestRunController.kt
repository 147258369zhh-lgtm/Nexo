package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.approval.PendingApprovalNotifications
import io.github.mangi.nexo.agent.control.AppControlApprovalQueue

internal fun testRunController(parent: AgentRunController? = null) = AgentRunController(
    approvals = parent?.approvals ?: AppControlApprovalQueue(
        effectiveMode = { error("Unexpected permission lookup") },
        notifications = PendingApprovalNotifications(0) { _, _ -> error("Unexpected notification") },
    ),
    resolveEffect = { _, _ -> error("Unexpected tool") },
    replayVerdict = { error("Unexpected replay") },
    instructionParent = parent,
)
