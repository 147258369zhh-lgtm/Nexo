package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.data.model.ReasoningEffort
import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONObject

internal object GeminiInteractionsProvider : AgentProviderClient {
    override val id = GeminiInteractionsClient.id
    override val capabilities = GeminiInteractionsClient.capabilities

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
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
            options = config.geminiInteractionsOptions(),
            messages = request.messages,
            tools = request.effectiveTools,
            budgetCeiling = request.budgetOutputTokenCeiling,
            contextCeiling = request.providerContextOutputCeiling,
            clientForEndpoint = { endpoint ->
                ModelHttpTransport.forEndpoint(AgentHttpClient.modelClient(request.purpose), endpoint, config.allowInsecureHttp)
            },
            registerCancellation = { cancel -> AutoCloseable(runController.register(cancel)::close) },
            checkActive = runController::throwIfCancelled,
            onEvent = onEvent,
        )
    }
}

internal fun GeminiInteractionsRequest.build(
    config: AgentModelClient.ModelConfig,
    messages: JSONArray,
    tools: JSONArray,
): JSONObject = build(config.geminiInteractionsOptions(), messages, tools)

private fun AgentModelClient.ModelConfig.geminiInteractionsOptions(): GeminiInteractionsRequestOptions {
    val effort = effectiveReasoningEffort
    return GeminiInteractionsRequestOptions(
        model = model,
        extraBodyJson = extraBodyJson,
        searchEnabled = usesHostedWebSearch,
        thinkingLevel = effort.takeUnless { it == ReasoningEffort.DEFAULT }?.wireValue,
        supportsThinkingLevel = effort in reasoningCapabilities?.supportedEfforts.orEmpty(),
        mergeCustomBody = { body, protectedFields ->
            RequestBodyMerge.mergeCustomBody(body, customBody.filterNot { it.key in protectedFields })
        },
    )
}
