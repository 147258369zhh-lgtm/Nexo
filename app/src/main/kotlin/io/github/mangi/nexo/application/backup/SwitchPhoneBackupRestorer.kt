package io.github.mangi.nexo.application.backup

import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.ApprovalPreferenceBackupTransfer
import io.github.mangi.nexo.agent.control.SettingsGrantStore
import io.github.mangi.nexo.agent.memory.MemoryLexicalIndex
import io.github.mangi.nexo.agent.memory.kb.KnowledgeBaseRepository
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoAutomationDatabase
import io.github.mangi.nexo.storage.NexoCoreDatabase

/** App bindings for startup restore. Opening a database is deferred until its tables are selected. */
internal object SwitchPhoneBackupRestorer : SwitchPhoneRestore<BackupSecretStores>(
    layout = SwitchPhoneModuleLayout,
    payloads = SwitchPhoneModuleLayout.payloadVerifier,
    settings = SwitchPhoneModuleLayout.settings,
    currentVersions = DatabaseRegistry::currentVersions,
    scanner = { SwitchPhoneBackupScanner },
    exporter = { SwitchPhoneBackupExporter },
    defaultStores = { context, cipher -> BackupSecretStores.default(context, cipher) },
    cipherOf = BackupSecretStores::providerKeyCipher,
    applySecrets = SwitchPhoneRestoreRollback::applySecrets,
    logger = AndroidAgentLogger,
    closeDatabases = DatabaseRegistry::closeAllForRestore,
    beforeSnapshot = { SwitchPhoneRestoreRollback.beforeSnapshotUnitCopy },
    readBlockers = ApprovalPreferenceBackupTransfer::localBlockersBeforeFullRestore,
    restoreApprovals = { context, evidence, blockers ->
        val store = ApprovalLearningStore(context)
        store.restoreEvidence(
            backup = evidence ?: store.exportEvidence(),
            clearRuntimeState = true,
            localBlockers = blockers,
        )
        SettingsGrantStore(context).invalidateAfterBackupRestore()
    },
    restoreDatabases = { context, selectedModules, payloads, includeNotepad ->
        SwitchPhoneTableRestore.apply(
            layout = SwitchPhoneModuleLayout,
            selected = selectedModules,
            snapshots = payloads.mapValues { it.value.tables },
            includeNotepad = includeNotepad,
            core = { NexoCoreDatabase.get(context).openHelper.writableDatabase },
            automation = { NexoAutomationDatabase.get(context).openHelper.writableDatabase },
            a2a = { A2ADatabase.get(context).openHelper.writableDatabase },
            chunkMarkdown = KnowledgeBaseRepository::chunkMarkdown,
            query = MemoryLexicalIndex::query,
        )
    },
)
