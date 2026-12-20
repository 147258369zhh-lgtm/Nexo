package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentToolProtocol

/** All nested calls share the parent controller and reserve budget before entering the audit. */
fun RuntimeInvocationScope.auditedTools(
    runId: String,
    runController: AgentRunController,
    explicitFilePaths: List<String>,
    executionAudit: AgentToolExecutionAudit,
    replay: RunToolReplay,
    beforeNestedCall: () -> Unit,
    dispatch: suspend (AgentToolProtocol.ToolCall, (AgentToolProtocol.ToolCall, String) -> Unit) -> AgentToolProtocol.ToolResult,
): AgentToolProtocol.ToolExecutor {
    val routed = AgentToolProtocol.ToolExecutor { requestedCall ->
        val normalized = RunToolArguments.normalizeWorkflowToolCall(requestedCall)
        val call = RunToolArguments.bindExplicitFile(normalized, explicitFilePaths)
        executionAudit.executeSuspend(runId, runController, call, { replay.recordSettled(it, runController) }) { onDispatch ->
            dispatch(call, onDispatch)
        }
    }
    return AgentToolProtocol.ToolExecutor { call ->
        withControllerSuspend(runController) {
            withNestedToolsSuspend(AgentToolProtocol.ToolExecutor { nested ->
                beforeNestedCall()
                routed.execute(nested)
            }) {
                routed.execute(call)
            }
        }
    }
}
