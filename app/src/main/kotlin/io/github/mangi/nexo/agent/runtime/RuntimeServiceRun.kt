package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.overlay.AgentOverlayState

internal class RuntimeServiceRun(
    initialRequest: AgentRuntimeWire.RunRequest,
    session: AgentRuntimeSession,
    incoming: AgentRuntimeWire.IncomingRunRequest? = null,
    onRequestIngested: () -> Unit = {},
) : RuntimeRunHandle<AgentRuntimeSession>(initialRequest, session, incoming, onRequestIngested) {
    var overlayState: AgentOverlayState = AgentOverlayState.Initial
    var hasExecutedForegroundTool: Boolean = false
    var completedContext: CompletedRunContext? = null

    /** Only for the private approval store. Archives and client replies must use snapshotRequest. */
    internal fun approvalSnapshot(): AgentRuntimeWire.RunRequest {
        val prepared = request
        val snapshot = snapshotRequest(prepared)
        return if (prepared.operation == AgentRuntimeWire.OP_DIRECT_MEDIA) {
            snapshot.copy(directMediaArguments = prepared.directMediaArguments)
        } else snapshot
    }
}

internal data class CompletedRunContext(
    val request: AgentRuntimeWire.RunRequest,
    val response: io.github.mangi.nexo.agent.model.AgentModelResponse.Text,
)
