package io.github.mangi.nexo.agent.cli

import android.content.Context
import io.github.mangi.nexo.agent.cloud.CloudDocumentTools
import io.github.mangi.nexo.agent.cloud.CloudToolContext
import io.github.mangi.nexo.agent.memory.LocalEmbeddingMemoryProvider
import io.github.mangi.nexo.agent.memory.MemoryEmbeddingRegistry
import io.github.mangi.nexo.agent.model.BudgetedAgentProvider
import io.github.mangi.nexo.agent.model.LocalEmbeddingRuntime
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.ProviderClientFactory
import io.github.mangi.nexo.agent.model.ProviderEvent
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.model.ProviderRequestPurpose
import io.github.mangi.nexo.agent.model.completeSuspend
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentTokenPriceStore
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.LocalModelRepository
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import org.json.JSONArray

internal fun NexoCliOpenAiProxy.Companion.default(contextProvider: () -> Context?): NexoCliOpenAiProxy =
    NexoCliOpenAiProxy(NexoCliModelBridge(contextProvider))

internal fun CliLlmCompletionRequest.applyTo(config: ModelConfig): ModelConfig =
    config.withCompletionParameters(temperature, topP, maxTokens, toolChoice)

internal class NexoCliModelBridge(private val contextProvider: () -> Context?) : OpenAiProxyBackend {
    private fun context() = contextProvider() ?: error("Host context unavailable")

    private suspend fun catalog() =
        cliResult { NexoModelCatalog.ensureLoadedSnapshot() }.getOrNull()?.enabledModelsWithCredentials()
            ?: emptySequence()

    private fun router(context: Context): CliModelRouter<ModelConfig> {
        val local = LocalModelDiscovery(context, LocalModelRepository)
        return CliModelRouter(
            initialize = local::initialize,
            localModels = {
                local.listed().map { record ->
                    CliModelDescriptor(
                        record.id, record.displayName, local.providerId(record.format), isLocal = true,
                        supportsVision = record.supportsVision, isEmbedding = "embedding" in record.outputModalities,
                    )
                }
            },
            configuredModels = {
                catalog().map { (provider, model) ->
                    CliModelDescriptor(
                        model.modelId, model.displayName.ifBlank { model.modelId }, provider.id,
                        isLocal = NexoModelCatalog.isLocalBuiltInProvider(provider.id),
                        supportsVision = Model.IMAGE_MODALITY in model.inputModalities,
                    )
                }.toList()
            },
            local = local::chat,
            configured = { NexoModelCatalog.resolveRuntimeConfig(it) },
            primary = { NexoModelCatalog.currentPrimaryRuntimeConfig() },
            vision = {
                catalog().firstOrNull { Model.IMAGE_MODALITY in it.model.inputModalities }
                    ?.let { RuntimeConfigRepository.buildRuntimeConfig(it.provider, it.model) }
            },
            supportsVision = ModelConfig::supportsImageInput,
        )
    }

    override suspend fun listModels() = listModels(localOnly = false)

    suspend fun listModels(localOnly: Boolean) = router(context()).listModels(localOnly)

    override suspend fun completeChat(request: CliLlmCompletionRequest): CliLlmCompletionResult {
        val context = context()
        return router(context).complete(request) { baseConfig, req ->
            val config = req.applyTo(baseConfig)
            val runController = AgentRunController()
            if (req.localOnly) runController.requireOnDeviceProcessing()
            val provider = BudgetedAgentProvider.wrap(ProviderClientFactory.getClient(config))
            val startedAt = System.currentTimeMillis()
            var usage: AgentTokenUsage? = null
            val requestTools = req.tools ?: JSONArray()
            val response = provider.completeSuspend(
                request = ProviderRequest(
                    config = config,
                    messages = req.messages,
                    tools = requestTools,
                    purpose = ProviderRequestPurpose.CHAT,
                    contextOutputTokenCeiling = req.maxTokens,
                ),
                runController = runController,
            ) { event ->
                if (event is ProviderEvent.Usage) usage = event.usage
            }
            io.github.mangi.nexo.agent.runtime.AgentRunMetricsStore.recordUtilityModelUsage(
                prices = ::AgentTokenPriceStore,
                operation = "cli_llm",
                providerId = config.providerId,
                modelId = config.model,
                modelName = config.model,
                usage = usage,
                durationMs = System.currentTimeMillis() - startedAt,
                succeeded = true,
                context = context,
            )
            cliCompletionResult(
                config.model, config.providerId, config.isEmbeddedLocalTextModel(),
                response.assistantMessage, response.stopReason.name, usage?.inputTokens, usage?.outputTokens,
            )
        }
    }

    override suspend fun embed(text: String, modelId: String?, localOnly: Boolean): CliEmbeddingResult {
        val context = context()
        return CliEmbeddingRouter(
            registered = { input ->
                val provider = MemoryEmbeddingRegistry.provider
                if (provider != null && cliResult { provider.isReady() }.getOrDefault(false)) {
                    provider.embed(input)?.takeIf { it.isNotEmpty() }?.let {
                        CliEmbeddingResult(provider.modelId, it, provider.modelId.startsWith("local:"))
                    }
                } else null
            },
            installed = { input, hint ->
                val local = LocalModelDiscovery(context, LocalModelRepository)
                cliResult { local.initialize() }
                val record = local.embedding(hint) ?: LocalEmbeddingMemoryProvider.resolveInstalledEmbeddingRecord(context)
                record?.let {
                    val result = LocalEmbeddingRuntime.embed(context.applicationContext, it, input)
                    CliEmbeddingResult("local:${it.id}", result.vector, isLocal = true)
                }
            },
            cloud = { input, hint ->
                val config = CloudToolsSettingsRepository.resolveRuntimeConfig(context.applicationContext)
                cliCloudEmbedding(
                    input, hint, config.credentials.configured("bailian"), config.settings.bailian.embeddingModel,
                ) { args, save ->
                    val cloud = CloudToolContext(
                        androidContext = context.applicationContext,
                        controller = AgentRunController(),
                        resolveInput = { error("Unexpected file input") },
                        saveOutput = save,
                        scopeKey = "cli-embed",
                    )
                    CloudDocumentTools.executeConfigured(cloud, args, config)
                }
            },
        ).embed(text, localOnly, modelId)
    }
}
