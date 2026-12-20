package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.data.model.ModelPool
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal object ProviderClientFactory {
    private val transports = ModelProviderRouter<AgentProviderClient>(
        liteRt = { LiteRtLmAgentProvider },
        gguf = { LlamaCppAgentProvider },
        mnn = { MnnAgentProvider },
        chat = { OpenAiChatCompletionsProvider },
        responses = { OpenAiResponsesProvider },
        anthropic = { AnthropicMessagesProvider },
        gemini = { GeminiInteractionsProvider },
        vertex = { VertexGenerateContentProvider },
    )
    val gateway = ModelGateway()

    // Diagnostics must measure exactly the endpoint requested, even during a cooldown.
    fun transport(config: ModelConfig): AgentProviderClient = transports.getClient(config)
    fun getClient(config: ModelConfig): AgentProviderClient = GatewayClient(config)

    fun isEmbeddedClient(config: ModelConfig, provider: AgentProviderClient): Boolean =
        config.isEmbeddedLocalTextModel() && when (provider) {
            is GatewayClient -> provider.origin.providerId == config.providerId
            else -> transports.isEmbeddedClient(config, provider)
        }
}

internal class GatewayClient(val origin: ModelConfig) : SuspendingAgentProviderClient {
    private val primary = try {
        ProviderClientFactory.transport(origin)
    } catch (error: IllegalStateException) {
        if (error is java.util.concurrent.CancellationException || error is io.github.zhh_lgtm.nexo.run.RunStopSignal) throw error
        null
    }
    override val id get() = primary?.id ?: origin.providerId
    override val capabilities get() = primary?.capabilities ?: ProviderCapabilities(
        EndpointKind.CHAT_COMPLETIONS, false, false, false, false, false, false,
    )

    override fun estimateInputTokens(request: ProviderRequest, runController: AgentRunController) =
        primary?.estimateInputTokens(request, runController)

    private fun metered(config: ModelConfig): AgentProviderClient {
        val transport = try {
            ProviderClientFactory.transport(config)
        } catch (error: IllegalStateException) {
            if (error is java.util.concurrent.CancellationException || error is io.github.zhh_lgtm.nexo.run.RunStopSignal) throw error
            throw AgentModelFailure("MODEL_CONFIGURATION_INVALID", false, error.message.orEmpty(), error)
        }
        return BudgetedAgentProvider.wrap(transport)
    }

    private fun requirements(request: ProviderRequest) = ModelCandidateRouteRequest(
        estimatedInputTokens = ContextBudgetPolicy.estimateMessages(request.messages) +
            ContextBudgetPolicy.estimateTextTokens(request.effectiveTools.toString()),
        requiredTools = request.effectiveTools.length() > 0,
    )

    private fun group(controller: AgentRunController, request: ProviderRequest) =
        if (request.purpose == ProviderRequestPurpose.CHAT) controller.modelPool else ModelPool.BACKGROUND

    override suspend fun completeSuspend(
        request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val group = group(runController, request)
        val accounts = mutableMapOf<ModelConfig, MagpieAttemptRouter>()
        var current: MagpieAttemptRouter? = null
        var successfulRequest: ProviderRequest? = null
        val context = currentCoroutineContext()
        val response = ProviderClientFactory.gateway.execute(
            request, group, runController.isOnDeviceOnly,
            pool = {
                if (request.purpose == ProviderRequestPurpose.TRANSCRIPT_REFINE && request.config.externalDocumentCloudAuthorized) {
                    emptyList()
                } else {
                    runController.preferredAlternates + NexoModelCatalog.gatewayPool(request.config, requirements(request), group)
                }
            },
            checkStop = { context.ensureActive(); runController.throwIfCancelled() },
            selectAccount = { candidate ->
                val router = accounts.getOrPut(candidate.config) { MagpieAttemptRouter() }
                current = router
                router.select(candidate)
            },
            failedAccount = { current?.failed(it) },
            onAttempt = { runController.onModelAttempt?.invoke(it) }, onEvent = onEvent,
        ) { actual, emit ->
            metered(actual.config).completeSuspend(actual, runController, emit).also { successfulRequest = actual }
        }
        successfulRequest?.let { current?.succeeded(it) }
        return response
    }

    override fun complete(
        request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val group = group(runController, request)
        val accounts = mutableMapOf<ModelConfig, MagpieAttemptRouter>()
        var current: MagpieAttemptRouter? = null
        var successfulRequest: ProviderRequest? = null
        val response = ProviderClientFactory.gateway.execute(
            request, group, runController.isOnDeviceOnly,
            pool = { runController.preferredAlternates + NexoModelCatalog.cachedPool(request.config, requirements(request), group) },
            checkStop = runController::throwIfCancelled,
            selectAccount = { candidate ->
                val router = accounts.getOrPut(candidate.config) { MagpieAttemptRouter() }
                current = router
                router.selectCached(candidate)
            },
            failedAccount = { current?.failed(it) },
            onAttempt = { runController.onModelAttempt?.invoke(it) }, onEvent = onEvent,
        ) { actual, emit ->
            metered(actual.config).complete(actual, runController, emit).also { successfulRequest = actual }
        }
        successfulRequest?.let { current?.succeeded(it) }
        return response
    }
}
