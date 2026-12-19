package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.control.NexoSettingsControlPlane
import io.github.mangi.nexo.data.datastore.SettingsDataStore

internal val SpeechSettingsRepository = SpeechConfigurationStore(SettingsDataStore) {
    NexoSettingsControlPlane.get(it)
}

internal val ServiceConnectionsRepository = ServiceConnectionsStore(
    SpeechSettingsRepository, WebToolsSettingsRepository, CloudToolsSettingsRepository,
)
