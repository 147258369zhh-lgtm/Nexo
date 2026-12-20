package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.model.ProviderClientFactory
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRunMetricsStore
import io.github.mangi.nexo.agent.runtime.AgentTokenPriceStore

internal val ProviderConnectionProbe = ProviderProbe(
    providers = ProviderRepository,
    health = ProviderConnectionHealthStore,
    fetchCatalog = RemoteModelFetcher::fetchCatalog,
    binding = ProviderCredentialRepository::binding,
    isCurrent = ProviderCredentialRepository::isCurrent,
    routing = RuntimeConfigRepository,
    newController = { AgentRunController() },
    client = ProviderClientFactory::getClient,
    recordUsage = { context, provider, model, usage, elapsedMs, ok ->
        AgentRunMetricsStore.recordUtilityModelUsage(
            prices = ::AgentTokenPriceStore,
            operation = "connection_probe",
            providerId = provider.id,
            modelId = model.id,
            modelName = model.displayName.ifBlank { model.modelId },
            usage = usage,
            durationMs = elapsedMs,
            succeeded = ok,
            context = context,
        )
    },
)
