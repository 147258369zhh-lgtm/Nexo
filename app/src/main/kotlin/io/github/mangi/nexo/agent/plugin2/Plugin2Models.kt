package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.model.ProviderClientFactory
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRunMetricsStore
import io.github.mangi.nexo.agent.runtime.AgentRuntimeRequestConfigResolver
import io.github.mangi.nexo.agent.runtime.AgentTokenPriceStore
import io.github.mangi.nexo.data.model.EntryTextModelRole
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository

internal val pluginModels = MiniAppVisionModelHelper(
    currentConfig = { RuntimeConfigRepository.currentRuntimeConfig() },
    fallbackConfig = { RuntimeConfigRepository.entryTextRuntimeConfig(EntryTextModelRole.NOTEBOOK) },
    route = { primary, requirements ->
        RuntimeConfigRepository.routeChatRuntimeConfig(
            primary, primary.model, requirements, pinned = false,
        ).selected?.config
    },
    allProviders = {
        ProviderRepository.ensureBuiltInsMerged()
        ProviderRepository.allProviders()
    },
    selectModel = { RuntimeConfigRepository.runtimeConfigForSelection(it) },
    restrict = AgentRuntimeRequestConfigResolver::restrictedConfig,
    newController = { AgentRunController() },
    provider = ProviderClientFactory::getClient,
    recordUsage = { config, usage, duration, succeeded ->
        AgentRunMetricsStore.recordUtilityModelUsage(
            prices = ::AgentTokenPriceStore,
            operation = "plugin2_vision_llm",
            providerId = config.providerId,
            modelId = config.model,
            modelName = config.model,
            usage = usage,
            durationMs = duration,
            succeeded = succeeded,
        )
    },
)
