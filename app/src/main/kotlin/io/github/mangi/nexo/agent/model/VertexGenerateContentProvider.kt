package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import okhttp3.OkHttpClient

/** Host adapter binding [VertexGenerateContentExecutor] to Android HTTP transport. */
internal object VertexGenerateContentProvider : AgentProviderClient {
    override val id = VertexGenerateContentClient.id
    override val capabilities = VertexGenerateContentClient.capabilities

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse = completeWithClient(request, runController, onEvent, AgentHttpClient.modelClient(request.purpose))

    internal fun completeWithClient(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
        baseClient: OkHttpClient,
    ): ProviderResponse = VertexGenerateContentExecutor.complete(
        request = request,
        runController = runController,
        clientForEndpoint = { endpoint, allowInsecureHttp ->
            ModelHttpTransport.forEndpoint(baseClient, endpoint, allowInsecureHttp)
        },
        onEvent = onEvent,
    )
}
