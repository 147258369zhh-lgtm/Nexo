package io.github.mangi.nexo.agent.model

interface ModelProvider<C : ModelCallControl> {
    val id: String
    val capabilities: ProviderCapabilities
    fun estimateInputTokens(request: ProviderRequest, runController: C): Int? = null

    /** Summaries run through the same metering and transport policy as model requests. */
    suspend fun completeSummary(
        request: ProviderRequest,
        runController: C,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse

    fun complete(
        request: ProviderRequest,
        runController: C,
        onEvent: (ProviderEvent) -> Unit = {}
    ): ProviderResponse
}

interface SuspendingModelProvider<C : ModelCallControl> : ModelProvider<C> {
    suspend fun completeSuspend(
        request: ProviderRequest,
        runController: C,
        onEvent: (ProviderEvent) -> Unit = {},
    ): ProviderResponse
}

suspend fun <C : ModelCallControl> ModelProvider<C>.completeSuspend(
    request: ProviderRequest,
    runController: C,
    onEvent: (ProviderEvent) -> Unit = {},
): ProviderResponse = if (this is SuspendingModelProvider<C>) {
    completeSuspend(request, runController, onEvent)
} else {
    complete(request, runController, onEvent)
}
