package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController

internal interface AgentProviderClient {
    val id: String
    val capabilities: ProviderCapabilities
    fun estimateInputTokens(request: ProviderRequest, runController: AgentRunController): Int? = null

    fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit = {}
    ): ProviderResponse
}

internal interface SuspendingAgentProviderClient : AgentProviderClient {
    suspend fun completeSuspend(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit = {},
    ): ProviderResponse
}

internal suspend fun AgentProviderClient.completeSuspend(
    request: ProviderRequest,
    runController: AgentRunController,
    onEvent: (ProviderEvent) -> Unit = {},
): ProviderResponse = if (this is SuspendingAgentProviderClient) {
    completeSuspend(request, runController, onEvent)
} else {
    complete(request, runController, onEvent)
}
