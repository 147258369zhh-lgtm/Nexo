package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.provider.GeminiModelCapabilities
import okhttp3.OkHttpClient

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
    ): ProviderResponse {
        val config = request.effectiveConfig
        val effort = config.effectiveReasoningEffort
        val modelReasoning = GeminiModelCapabilities.reasoningCapabilities(config.model)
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
            baseClient = ModelHttpTransport.forEndpoint(
                baseClient,
                VertexEndpoint.url(config.geminiEndpointMode, config.baseUrl, config.model, stream = true),
                config.allowInsecureHttp,
            ),
            registerCancellation = { cancel -> AutoCloseable(runController.register(cancel)::close) },
            checkActive = runController::throwIfCancelled,
            onEvent = onEvent,
        )
    }
}
