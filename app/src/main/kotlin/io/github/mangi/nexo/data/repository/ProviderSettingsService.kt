package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.agent.control.NexoAppControlRegistry
import io.github.mangi.nexo.agent.control.NexoSettingsControlPlane
import io.github.mangi.nexo.data.model.ProviderSetting

internal val providerDiscovery = ProviderDiscovery()

internal fun ProviderSettingsService(
    context: Context,
    fetchCatalog: suspend (ProviderSetting) -> Result<RemoteModelCatalog> = RemoteModelFetcher::fetchCatalog,
): ProviderSettingsService {
    val app = context.applicationContext
    return ProviderSettingsService(
        context = app,
        fetchCatalog = fetchCatalog,
        providers = ProviderRepository,
        models = ModelRepository,
        health = ProviderConnectionHealthStore,
        discovery = providerDiscovery,
        controlProvider = { NexoAppControlRegistry.providerSettings },
        mutate = { id, parameters, source, execute ->
            NexoSettingsControlPlane.get(app).mutateOwnedSettingsFromUi(id, parameters, source, execute)
        },
    )
}
