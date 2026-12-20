package io.github.mangi.nexo.application.backup

import io.github.mangi.nexo.agent.connector.connectorConfigStore
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.McpSecretStore
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.mangi.nexo.fork.a2a.A2AInboundConfigStore
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.MediaArtifactStore
import io.github.mangi.nexo.storage.NexoCoreDatabase

internal object SwitchPhoneBackupScanner : SwitchPhonePreflight(
    layout = SwitchPhoneModuleLayout,
    settings = SwitchPhoneModuleLayout.settings,
    mediaCount = { MediaArtifactStore.stats(it).first },
    connectorCount = { connectorConfigStore(it).load().size },
    databaseStats = { DatabaseRegistry.snapshotStats(it) },
    coreOpen = { NexoCoreDatabase.isOpen() },
    providers = { NexoCoreDatabase.get(it).providerDao() },
    speechCredentials = { SpeechSettingsRepository.credentials(it) },
    cloudCredentials = { CloudToolsSettingsRepository.credentials(it) },
    mcpPreferences = McpSecretStore.PREFERENCES_NAME,
    protectedMcpPreferences = McpSecretStore.PROTECTED_PREFERENCES_NAME,
    hasInboundToken = { !A2AInboundConfigStore(it).loadToken().isNullOrBlank() },
    hasConnectorCredentials = { connectorConfigStore(it).exportCredentials().isNotEmpty() },
)
