package io.github.mangi.nexo.application.conversation

import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire

internal val AgentRuntimeWire.RunResult.waitingForApproval: Boolean
    get() = !ok && (failureCode == "WAITING_FOR_APPROVAL" ||
        pause?.kind == AgentRuntimeWire.RunPause.KIND_APPROVAL_SUSPENDED)

internal fun AgentRuntimeWire.RunResult.approvalNotice(runId: String) = SystemNoticeMessageUi(
    id = "assistant-$runId-approval",
    code = SystemNoticeCode.ApprovalWaiting,
    approvalId = pause?.pendingCallId?.takeIf(String::isNotBlank),
)
