package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import org.json.JSONArray
import org.json.JSONObject

internal object AnthropicMessagesProvider : AgentProviderClient {
    override val id = AnthropicMessagesClient.id
    override val capabilities = AnthropicMessagesClient.capabilities

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val config = request.effectiveConfig
        return AnthropicMessagesClient.complete(
            config = AnthropicMessagesCallConfig(
                baseUrl = config.baseUrl,
                apiKey = config.apiKey,
                anthropicVersion = config.anthropicVersion,
                requestOptions = config.anthropicRequestOptions(),
                retryWithAdaptiveThinking = request.retryWithAnthropicAdaptiveThinking,
            ),
            messages = request.messages,
            tools = request.effectiveTools,
            budgetCeiling = request.budgetOutputTokenCeiling,
            contextCeiling = request.providerContextOutputCeiling,
            configureHeaders = { headers ->
                ProviderRequestHeaders.mergeInto(headers, config.baseUrl, config.customHeaders, request.sessionId)
            },
            clientForEndpoint = { endpoint ->
                ModelHttpTransport.forEndpoint(AgentHttpClient.modelClient(request.purpose), endpoint, config.allowInsecureHttp)
            },
            registerCancellation = { cancel -> AutoCloseable(runController.register(cancel)::close) },
            checkActive = runController::throwIfCancelled,
            onEvent = onEvent,
        )
    }

    internal fun buildRequestJson(
        config: AgentModelClient.ModelConfig,
        messages: JSONArray,
        tools: JSONArray,
    ): JSONObject = AnthropicMessagesRequest.build(config.anthropicRequestOptions(), messages, tools)
}

private fun AgentModelClient.ModelConfig.anthropicRequestOptions() = AnthropicMessagesRequestOptions(model) { request ->
    RequestBodyMerge.mergeCustomBody(request, customBody)
    val explicitMaxTokens = request.opt("max_tokens").takeIf { customBody.any { body -> body.key == "max_tokens" } }
    ProviderReasoning.applyAnthropicRequest(request, this)
    if (explicitMaxTokens != null) request.put("max_tokens", explicitMaxTokens)
}
