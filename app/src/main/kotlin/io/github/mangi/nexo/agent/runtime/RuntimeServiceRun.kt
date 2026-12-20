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
}
