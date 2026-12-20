package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.ModelConfig

/** Select a trusted runtime connection after materializing and constraining the entry request. */
class RuntimeRequestModels(
    private val oem: suspend (String, String, String) -> ModelConfig?,
    private val oauth: suspend (String, String, String) -> ModelConfig?,
    private val primary: suspend () -> ModelConfig?,
    private val floatingAssistant: suspend () -> ModelConfig?,
) {
    internal class RuntimeConfigUnavailableException : IllegalStateException()

    internal suspend fun prepareIncomingRequest(
        incoming: AgentRuntimeWire.IncomingRunRequest,
        run: RuntimeRunHandle<AgentRuntimeSession>,
        isNexoProcess: Boolean,
    ): AgentRuntimeWire.RunRequest {
        run.session.controller.throwIfCancelled()
        run.awaitPredecessorsSuspend()
        val request = AgentRuntimeRequestConfigResolver.constrainPresentation(
            AgentRuntimeImageTransfer.materialize(incoming),
            isNexoProcess,
        )
        return resolve(request, isNexoProcess)
    }

    internal suspend fun resolve(
        request: AgentRuntimeWire.RunRequest,
        isNexoProcess: Boolean,
    ): AgentRuntimeWire.RunRequest {
        if (!AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(request, isNexoProcess)) {
            return request
        }
        val runtimeConfig = when {
            !isNexoProcess -> oem(
                request.config.providerId,
                request.config.authMode,
                request.config.model,
            )
            request.handoff?.source == AgentRuntimeWire.A2A_HANDOFF_SOURCE ->
                primary()
            AgentRuntimeRequestConfigResolver.usesDefaultRuntimeConfig(request) ->
                floatingAssistant()
            else -> oauth(
                request.config.providerId,
                request.config.authMode,
                request.config.model,
            )
        } ?: throw RuntimeConfigUnavailableException()
        return AgentRuntimeRequestConfigResolver.applyRuntimeConfig(request, runtimeConfig, isNexoProcess)
    }
}
