package io.github.mangi.nexo.agent.runtime

import android.os.Messenger
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest

/** Host-owned tool replay policy and authenticated child creation. */
class AgentRuntimeSession(
    runId: String,
    controller: AgentRunController,
    eventSink: ((AgentEvent) -> Unit)? = null,
    resultSink: ((AgentRuntimeWire.RunResult) -> Unit)? = null,
    operation: String = AgentRuntimeWire.OP_CHAT,
    beforeTerminalPublish: (AgentRuntimeWire.RunResult) -> Unit = {},
    telemetry: AgentRunTelemetry? = null,
    eventRecorder: ((AgentEvent) -> Unit)? = null,
    terminalRecorder: ((AgentRuntimeWire.RunResult) -> Unit)? = null,
    executionStartRecorder: () -> Unit = {},
    checkpointRecorder: (List<ConversationMessage>, AgentContextSnapshot?) -> Unit = { _, _ -> },
    private val childExecutionFactory: ((String, String, RunBudget, AgentRunController) -> NexoExecutionRecorder)? = null,
    inputRecorder: (List<ConversationMessage>, String, Int) -> Unit = { _, _, _ -> },
    executionRequest: RunRequest? = null,
    approvalSuspensionRecorder: ((PendingApprovalRequest, List<ConversationMessage>, AgentContextSnapshot?) -> Unit)? = null,
    internal val approvalReply: Messenger? = null,
) : RuntimeExecutionSession<AgentRunController>(
    runId = runId,
    controller = controller,
    replayVerdict = controller.replayVerdict,
    eventSink = eventSink,
    resultSink = resultSink,
    operation = operation,
    beforeTerminalPublish = beforeTerminalPublish,
    telemetry = telemetry,
    eventRecorder = eventRecorder,
    terminalRecorder = terminalRecorder,
    executionStartRecorder = executionStartRecorder,
    checkpointRecorder = checkpointRecorder,
    inputRecorder = inputRecorder,
    executionRequest = executionRequest,
    approvalSuspensionRecorder = approvalSuspensionRecorder,
) {
    fun openChildExecution(operation: String, session: String, budget: RunBudget,
        childController: AgentRunController): NexoExecutionRecorder? =
        childExecutionFactory?.invoke(operation, session, budget, childController)
}
