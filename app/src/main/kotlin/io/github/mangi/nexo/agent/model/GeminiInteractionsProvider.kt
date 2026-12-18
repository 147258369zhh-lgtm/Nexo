package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import org.json.JSONArray
import org.json.JSONObject

/** Host adapter binding [GeminiInteractionsExecutor] to Android HTTP transport. */
internal object GeminiInteractionsProvider : AgentProviderClient {
    override val id = GeminiInteractionsClient.id
    override val capabilities = GeminiInteractionsClient.capabilities

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse = GeminiInteractionsExecutor.complete(
        request = request,
        runController = runController,
        clientForEndpoint = { endpoint, allowInsecureHttp ->
            ModelHttpTransport.forEndpoint(AgentHttpClient.modelClient(request.purpose), endpoint, allowInsecureHttp)
        },
        onEvent = onEvent,
    )
}

internal fun GeminiInteractionsRequest.build(
    config: ModelConfig,
    messages: JSONArray,
    tools: JSONArray,
): JSONObject = GeminiInteractionsExecutor.buildRequestJson(config, messages, tools)
