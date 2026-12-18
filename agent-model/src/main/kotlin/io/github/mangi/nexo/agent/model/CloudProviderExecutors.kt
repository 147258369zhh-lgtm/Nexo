package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.provider.GeminiModelCapabilities
import okhttp3.Headers
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure `:agent-model` executors for Anthropic Messages, Gemini Interactions, and Vertex GenerateContent,
 * decoupling request/option projection from `:app`'s OkHttp singleton and `AgentRunController`.
 */
object AnthropicMessagesExecutor {
    fun complete(
        request: ProviderRequest,
        runController: ModelCallControl,
        clientForEndpoint: (endpoint: String, allowInsecureHttp: Boolean) -> OkHttpClient,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val config = request.effectiveConfig
        return AnthropicMessagesClient.complete(
            config = AnthropicMessagesCallConfig(
                baseUrl = config.baseUrl,
                apiKey = config.apiKey,
                anthropicVersion = config.anthropicVersion,
                requestOptions = requestOptions(config),
                retryWithAdaptiveThinking = request.retryWithAnthropicAdaptiveThinking,
            ),
            messages = request.messages,
            tools = request.effectiveTools,
            budgetCeiling = request.budgetOutputTokenCeiling,
            contextCeiling = request.providerContextOutputCeiling,
            configureHeaders = { headers ->
                ProviderRequestHeaders.mergeInto(headers, config.baseUrl, config.customHeaders, request.sessionId)
            },
            clientForEndpoint = { endpoint -> clientForEndpoint(endpoint, config.allowInsecureHttp) },
            registerCancellation = runController::registerCancel,
            checkActive = runController::throwIfCancelled,
            onEvent = onEvent,
        )
    }

    fun buildRequestJson(
        config: ModelConfig,
        messages: JSONArray,
        tools: JSONArray,
    ): JSONObject = AnthropicMessagesRequest.build(requestOptions(config), messages, tools)

    private fun requestOptions(config: ModelConfig) = AnthropicMessagesRequestOptions(config.model) { request ->
        RequestBodyMerge.mergeCustomBody(request, config.customBody)
        val explicitMaxTokens = request.opt("max_tokens").takeIf { config.customBody.any { body -> body.key == "max_tokens" } }
        ProviderReasoning.applyAnthropicRequest(request, config)
        if (explicitMaxTokens != null) request.put("max_tokens", explicitMaxTokens)
    }
}

object GeminiInteractionsExecutor {
    fun complete(
        request: ProviderRequest,
        runController: ModelCallControl,
        clientForEndpoint: (endpoint: String, allowInsecureHttp: Boolean) -> OkHttpClient,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val config = request.effectiveConfig
        val headers = Headers.Builder().apply {
            ProviderRequestHeaders.mergeInto(this, config.baseUrl, config.customHeaders, request.sessionId)
        }.build()
        return GeminiInteractionsClient.complete(
            baseUrl = config.baseUrl,
            apiKey = config.apiKey,
            additionalHeaders = headers,
            options = optionsFor(config),
            messages = request.messages,
            tools = request.effectiveTools,
            budgetCeiling = request.budgetOutputTokenCeiling,
            contextCeiling = request.providerContextOutputCeiling,
            clientForEndpoint = { endpoint -> clientForEndpoint(endpoint, config.allowInsecureHttp) },
            registerCancellation = runController::registerCancel,
            checkActive = runController::throwIfCancelled,
            onEvent = onEvent,
        )
    }

    fun buildRequestJson(
        config: ModelConfig,
        messages: JSONArray,
        tools: JSONArray,
    ): JSONObject = GeminiInteractionsRequest.build(optionsFor(config), messages, tools)

    private fun optionsFor(config: ModelConfig): GeminiInteractionsRequestOptions {
        val effort = config.effectiveReasoningEffort
        return GeminiInteractionsRequestOptions(
            model = config.model,
            extraBodyJson = config.extraBodyJson,
            searchEnabled = config.usesHostedWebSearch,
            thinkingLevel = effort.takeUnless { it == ReasoningEffort.DEFAULT }?.wireValue,
            supportsThinkingLevel = effort in config.reasoningCapabilities?.supportedEfforts.orEmpty(),
            mergeCustomBody = { body, protectedFields ->
                RequestBodyMerge.mergeCustomBody(body, config.customBody.filterNot { it.key in protectedFields })
            },
        )
    }
}

object VertexGenerateContentExecutor {
    fun complete(
        request: ProviderRequest,
        runController: ModelCallControl,
        clientForEndpoint: (endpoint: String, allowInsecureHttp: Boolean) -> OkHttpClient,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val config = request.effectiveConfig
        val effort = config.effectiveReasoningEffort
        val modelReasoning = GeminiModelCapabilities.reasoningCapabilities(config.model)
        val endpoint = VertexEndpoint.url(config.geminiEndpointMode, config.baseUrl, config.model, stream = true)
        return VertexGenerateContentClient.complete(
            config = VertexCallConfig(
                endpointMode = config.geminiEndpointMode,
                baseUrl = config.baseUrl,
                apiKey = config.apiKey,
                model = config.model,
                includeThoughts = effort != ReasoningEffort.OFF && modelReasoning != null,
                thinkingLevel = effort.takeUnless { it == ReasoningEffort.DEFAULT || it == ReasoningEffort.OFF }?.wireValue?.uppercase(),
                supportsThinkingLevel = effort in config.reasoningCapabilities?.supportedEfforts.orEmpty() &&
                    effort in modelReasoning?.supportedEfforts.orEmpty(),
            ),
            messages = request.messages,
            tools = request.effectiveTools,
            purpose = request.purpose,
            budgetCeiling = request.budgetOutputTokenCeiling,
            contextCeiling = request.providerContextOutputCeiling,
            baseClient = clientForEndpoint(endpoint, config.allowInsecureHttp),
            registerCancellation = runController::registerCancel,
            checkActive = runController::throwIfCancelled,
            onEvent = onEvent,
        )
    }
}
