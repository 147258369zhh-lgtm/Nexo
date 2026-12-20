package io.github.mangi.nexo.application.backup

import io.github.mangi.nexo.BuildConfig
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoAutomationDatabase
import io.github.mangi.nexo.storage.NexoCoreDatabase

internal object SwitchPhoneBackupExporter : SwitchPhoneExport<BackupSecretStores>(
    layout = SwitchPhoneModuleLayout,
    settings = SwitchPhoneModuleLayout.settings,
    scanner = SwitchPhoneBackupScanner,
    snapshots = SwitchPhoneSnapshots<NexoCoreDatabase, NexoAutomationDatabase>(
        layout = SwitchPhoneModuleLayout,
        settings = SwitchPhoneModuleLayout.settings,
        verifier = SwitchPhoneModuleLayout.payloadVerifier,
        withCoreReadSnapshot = { context, read -> DatabaseRegistry.withCoreReadSnapshot(context, read) },
        withAutomationReadSnapshot = { context, read -> DatabaseRegistry.withAutomationReadSnapshot(context, read) },
        providerDao = NexoCoreDatabase::providerDao,
        openA2A = { A2ADatabase.get(it) },
        exportEvidence = { ApprovalLearningStore(it).exportEvidence() },
    ),
    versionName = BuildConfig.VERSION_NAME,
    databaseVersions = SwitchPhoneModuleLayout::currentBackedUpDatabaseVersions,
    defaultStores = { context, cipher -> BackupSecretStores.default(context, cipher) },
    captureSecrets = { context, modules, stores ->
        SwitchPhoneModuleLayout.capturePortableSecrets(context, modules, stores.providerKeyCipher, stores)
    },
)
