package io.github.mangi.nexo.agent.workflow

import io.github.mangi.nexo.agent.runtime.AgentEvent

fun WorkflowRunPolicyEngine.observe(
    event: AgentEvent.ToolFinished,
    arguments: String = "",
    rawResult: String = "",
    verifiedResult: Boolean = true,
) = observeTool(
    observation = WorkflowToolObservation(
        toolCallId = event.toolCallId,
        round = event.round,
        name = event.name,
        success = event.success,
        effectUnknown = event.effectUnknown,
        failureCode = event.failureCode,
    ),
    arguments = arguments,
    rawResult = rawResult,
    verifiedResult = verifiedResult,
)
