package io.github.mangi.nexo.data.datastore

import android.content.Context

internal object SettingsDataStore : SettingsStorage() {
    @Synchronized
    fun init(context: Context) {
        val processName = runCatching { android.app.Application.getProcessName() }.getOrNull()
        check(!io.github.mangi.nexo.AppProcessPolicy.isSecondaryProcess(processName)) {
            "SettingsDataStore.init(context) must only be called in the main process (process=$processName)"
        }
        val application = context.applicationContext
        io.github.mangi.nexo.data.repository.RelayCapabilityOverrideStore.initialize(
            application, io.github.mangi.nexo.data.repository.RemoteModelFetcher::fetch,
        )
        if (initializeStorage(application)) {
            io.github.mangi.nexo.data.repository.AppearanceSettingsRepository.invalidateStartupSnapshot()
        }
    }
}
