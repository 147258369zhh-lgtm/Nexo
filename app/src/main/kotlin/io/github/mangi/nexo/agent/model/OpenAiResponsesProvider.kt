package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import java.io.InputStream
import org.json.JSONArray
import org.json.JSONObject

/** Host adapter binding [OpenAiResponsesExecutor] to Android HTTP transport and OAuth credentials. */
internal object OpenAiResponsesProvider : AgentProviderClient {
    override val id = OpenAiResponsesClient.id
    override val capabilities = OpenAiResponsesClient.capabilities

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse = OpenAiResponsesExecutor.complete(
        request = request,
        runController = runController,
        clientForEndpoint = { endpoint, allowInsecureHttp ->
            ModelHttpTransport.forEndpoint(AgentHttpClient.modelClient(request.purpose), endpoint, allowInsecureHttp)
        },
        executeHttp = { httpClient, providerId, authMode, httpRequest, _, onAuthRetry, consume ->
            AuthorizedProviderHttp.execute(
                client = httpClient,
                providerId = providerId,
                authMode = authMode,
                request = httpRequest,
                controller = runController,
                onAuthenticationRetry = onAuthRetry,
                consume = consume,
            )
        },
        onEvent = onEvent,
    )

    internal fun buildRequestJson(
        config: ModelConfig,
        messages: JSONArray,
        tools: JSONArray,
    ): JSONObject = OpenAiResponsesExecutor.buildRequestJson(config, messages, tools)

    internal fun readStreamingResponse(
        stream: InputStream?,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): JSONObject = OpenAiResponsesClient.readStreaming(stream, runController::throwIfCancelled, onEvent)
}
