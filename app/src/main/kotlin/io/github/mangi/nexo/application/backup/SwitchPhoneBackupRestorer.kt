package io.github.mangi.nexo.application.backup

import androidx.room.support.getSupportWrapper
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
import io.github.mangi.nexo.storage.NotebookExport
import android.database.Cursor
import org.json.JSONArray
import org.json.JSONObject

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
    exportRestoredNotebook = { context, target, tables ->
        val records = JSONObject()
        tables.forEach { table ->
            check(!records.has(table.table) && table.columns.distinct().size == table.columns.size)
            val rows = JSONArray()
            table.rows.forEach { row ->
                check(row.size == table.columns.size)
                val record = JSONObject()
                row.forEachIndexed { index, cell ->
                    val values = listOf(cell.longValue, cell.doubleValue, cell.stringValue, cell.blobBase64)
                    val expected = when (cell.type) {
                        Cursor.FIELD_TYPE_NULL -> -1
                        Cursor.FIELD_TYPE_INTEGER -> 0
                        Cursor.FIELD_TYPE_FLOAT -> 1
                        Cursor.FIELD_TYPE_STRING -> 2
                        Cursor.FIELD_TYPE_BLOB -> 3
                        else -> error("Invalid notebook cell type")
                    }
                    check(values.withIndex().all { (i, value) -> (value != null) == (i == expected) })
                    record.put(table.columns[index], if (expected == -1) JSONObject.NULL else values[expected])
                }
                rows.put(record)
            }
            records.put(table.table, rows)
        }
        NotebookExport.exportRestored(context, records, target)
    },
    restoreDatabases = { context, selectedModules, payloads, includeNotepad ->
        SwitchPhoneTableRestore.apply(
            layout = SwitchPhoneModuleLayout,
            selected = selectedModules,
            snapshots = payloads.mapValues { it.value.tables },
            includeNotepad = includeNotepad,
            core = { NexoCoreDatabase.get(context).getSupportWrapper() },
            automation = { NexoAutomationDatabase.get(context).openHelper.writableDatabase },
            a2a = { A2ADatabase.get(context).openHelper.writableDatabase },
            chunkMarkdown = KnowledgeBaseRepository::chunkMarkdown,
            query = MemoryLexicalIndex::query,
        )
    },
)
