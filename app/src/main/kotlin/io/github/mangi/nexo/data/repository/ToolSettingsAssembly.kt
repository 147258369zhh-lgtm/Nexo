package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.datastore.SettingsDataStore

internal val CloudToolsSettingsRepository = CloudToolsStore(
    preferences = SettingsDataStore,
    providers = { ProviderRepository.allProviders() },
    readToken = { context, profile -> McpSecretStore(context).bearerToken(profile) },
    writeToken = { context, profile, value -> McpSecretStore(context).setBearerToken(profile, value) },
    unreadable = ::McpCredentialsUnavailable,
)

internal val WebToolsSettingsRepository = WebToolsStore(SettingsDataStore) { ProviderRepository.allProviders() }
