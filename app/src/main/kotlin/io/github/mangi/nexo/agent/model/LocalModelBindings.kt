package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRunMetricsStore
import io.github.mangi.nexo.agent.runtime.AgentTokenPriceStore
import io.github.mangi.nexo.data.repository.LocalModelRepository

internal val localModelNativeBenchmark = LocalModelNativeBenchmark(
    store = LocalModelRepository,
    controllerFactory = { AgentRunController() },
    providerFactory = { BudgetedAgentProvider.wrap(ProviderClientFactory.getClient(it)) },
    recordUsage = { config, record, usage, elapsed ->
        AgentRunMetricsStore.recordUtilityModelUsage(
            prices = ::AgentTokenPriceStore,
            operation = "local_benchmark",
            providerId = config.providerId,
            modelId = record.id,
            modelName = record.displayName.ifBlank { record.id },
            usage = usage,
            durationMs = elapsed,
            succeeded = true,
        )
    },
)

internal val lightweightChatToolsEnabled: (String) -> Boolean = { id ->
    LocalModelRepository.models.value.firstOrNull { it.id == id }?.runtimeSettings?.lightweightChatTools ?: true
}
