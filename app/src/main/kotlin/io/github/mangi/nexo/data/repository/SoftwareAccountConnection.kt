package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import kotlinx.coroutines.CoroutineScope

internal val providerAccounts = ProviderAccounts(
    providers = ProviderRepository,
    models = ModelRepository,
    saveProvider = { ProviderSettingsService(SettingsDataStore.applicationContext()).save(it) },
    syncPreferences = { RuntimeConfigRepository.syncToRemotePreferences(NexoApp.serviceInstance) },
    readAccount = ProviderCredentialRepository::account,
    authorize = ProviderCredentialRepository::login,
    revoke = ProviderCredentialRepository::disconnect,
    fetch = { RemoteModelFetcher.fetchCatalog(it).getOrThrow() },
    bindingCurrent = ProviderCredentialRepository::isCurrent,
    forget = ProviderCredentialRepository::forget,
    probe = ProviderConnectionProbe,
    health = ProviderConnectionHealthStore,
)

internal fun providerLoginStore(providerId: String, scope: CoroutineScope) =
    ProviderLoginStore(providerId, scope, providerAccounts, newController = { AgentRunController() })

internal val magpieGatewayCatalog = MagpieGatewayCatalog(
    providers = ProviderRepository,
    models = ModelRepository,
    saveProvider = { context, provider -> ProviderSettingsService(context).save(provider) },
    fetch = { RemoteModelFetcher.fetchCatalog(it).getOrThrow() },
    syncPreferences = { RuntimeConfigRepository.syncToRemotePreferences(NexoApp.serviceInstance) },
)
