package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import org.json.JSONArray
import org.json.JSONObject

/** Host adapter binding [AnthropicMessagesExecutor] to Android HTTP transport. */
internal object AnthropicMessagesProvider : AgentProviderClient {
    override val id = AnthropicMessagesClient.id
    override val capabilities = AnthropicMessagesClient.capabilities

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse = AnthropicMessagesExecutor.complete(
        request = request,
        runController = runController,
        clientForEndpoint = { endpoint, allowInsecureHttp ->
            ModelHttpTransport.forEndpoint(AgentHttpClient.modelClient(request.purpose), endpoint, allowInsecureHttp)
        },
        onEvent = onEvent,
    )

    internal fun buildRequestJson(
        config: ModelConfig,
        messages: JSONArray,
        tools: JSONArray,
    ): JSONObject = AnthropicMessagesExecutor.buildRequestJson(config, messages, tools)
}
