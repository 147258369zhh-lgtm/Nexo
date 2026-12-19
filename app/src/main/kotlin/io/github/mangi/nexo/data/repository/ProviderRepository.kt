package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.model.ProviderSetting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Binds the main-process database, credentials and discovery owner to the shared store. */
internal object ProviderRepository : ProviderStore<ProviderRepository.SettingsCatalog>(
    preferences = SettingsDataStore,
    openDao = { NexoDatabase.get(it).providerDao() },
    initializeCredentials = ProviderCredentialRepository::init,
    clearCredentials = ProviderCredentialRepository::forget,
    cancelDiscovery = { ProviderSettingsService.cancelDiscovery(it) },
    catalog = { providers, resolve -> ProviderRepository.SettingsCatalog(providers, resolve) },
) {
    /** Display state excludes keys and all custom request values, including model overrides. */
    internal class SettingsCatalog(
        val providers: List<ProviderSetting>,
        private val resolveConfiguration: () -> List<ProviderSetting>,
    ) {
        suspend fun <T> checkConfiguration(project: suspend (List<ProviderSetting>) -> T): T =
            withContext(Dispatchers.IO) { project(resolveConfiguration()) }
    }
}
