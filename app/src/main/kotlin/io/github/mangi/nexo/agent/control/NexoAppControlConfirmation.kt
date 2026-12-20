package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.agent.approval.PendingApprovalNotifier
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy

internal val NexoAppControlConfirmation = AppControlApprovalQueue(
    effectiveMode = AgentPermissionPolicy::effectiveMode,
    notifications = PendingApprovalNotifier,
)

internal val NexoControlPolicyAdapter = RuntimeControlAuthorization(
    permissions = AgentPermissionPolicy,
    approvals = NexoAppControlConfirmation,
)
