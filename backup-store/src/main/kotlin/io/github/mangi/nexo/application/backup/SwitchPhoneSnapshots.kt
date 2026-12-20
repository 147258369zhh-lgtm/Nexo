package io.github.mangi.nexo.application.backup

import androidx.room.support.getSupportWrapper
import android.content.Context
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import androidx.room.RoomDatabase
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.db.ProviderDao
import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.data.repository.NexoBackupFileTree
import io.github.zhh_lgtm.nexo.approval.ApprovalPreferenceBackup
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.ProcessOwnership
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

class SwitchPhoneSnapshots<Core : RoomDatabase, Automation : RoomDatabase>(
    private val layout: SwitchPhoneLayout,
    private val settings: SwitchPhoneSettings,
    private val verifier: SwitchPhonePayloadVerifier,
    private val withCoreReadSnapshot: suspend (Context, suspend (Core) -> Unit) -> Unit,
    private val withAutomationReadSnapshot: suspend (Context, suspend (Automation) -> List<LogicalTableSnapshot>) -> List<LogicalTableSnapshot>,
    private val providerDao: (Core) -> ProviderDao,
    private val openA2A: (Context) -> RoomDatabase,
    private val exportEvidence: (Context) -> ApprovalPreferenceBackup,
) {
    internal suspend fun captureModulePayloads(
        context: Context,
        orderedModules: List<BackupModuleId>,
        includeNotepad: Boolean,
    ): CapturedModules {
        val coreModules = orderedModules.filter {
            layout.coreTablesInInsertOrder(it, includeNotepad).isNotEmpty()
        }
        val coreTablesByModule = linkedMapOf<BackupModuleId, List<LogicalTableSnapshot>>()
        var providerIds = emptyList<String>()

        if (coreModules.isNotEmpty()) {
            withCoreReadSnapshot(context) { coreDb ->
                val sqlite = coreDb.getSupportWrapper()
                coreModules.forEach { module ->
                    val redactions = if (module == BackupModuleId.MODELS_AND_CREDENTIALS) {
                        mapOf("model_providers" to setOf("api_key", "api_key_ciphertext"))
                    } else emptyMap()
                    coreTablesByModule[module] = LogicalSqlSnapshot.dumpTables(
                        db = sqlite,
                        databaseName = ProcessOwnership.CORE_DB_NAME,
                        tables = layout.coreTablesInInsertOrder(module, includeNotepad),
                        columnRedactions = redactions,
                    )
                }
                if (BackupModuleId.MODELS_AND_CREDENTIALS in coreModules) {
                    providerIds = providerDao(coreDb).providers().map { it.provider.id }
                }
            }
        }

        val automationTables = if (BackupModuleId.TASKS_AND_AUTOMATION in orderedModules) {
            withAutomationReadSnapshot(context) { autoDb ->
                LogicalSqlSnapshot.dumpTables(
                    db = autoDb.openHelper.readableDatabase,
                    databaseName = ProcessOwnership.AUTOMATION_DB_NAME,
                    tables = layout.automationTablesToExport(BackupModuleId.TASKS_AND_AUTOMATION),
                )
            }
        } else emptyList()

        val a2aTables = if (BackupModuleId.SKILLS_AND_MCP in orderedModules) {
            captureA2ATablesWithRetry(context)
        } else emptyList()

        val filesDir = context.filesDir
        val payloads = linkedMapOf<BackupModuleId, SwitchPhoneModulePayload>()

        for (module in orderedModules) {
            currentCoroutineContext().ensureActive()
            val tables = buildList {
                coreTablesByModule[module]?.let(::addAll)
                if (module == BackupModuleId.TASKS_AND_AUTOMATION) addAll(automationTables)
                if (module == BackupModuleId.SKILLS_AND_MCP) addAll(a2aTables)
            }
            val prefs = layout.sharedPreferencesNames(module).map { prefName ->
                settings.dumpSharedPreferences(
                    context = context,
                    name = prefName,
                    scrubRuntimeApiKey = prefName == layout.AGENT_PREFS_NAME,
                )
            }
            val modelSettings = if (module == BackupModuleId.MODELS_AND_CREDENTIALS) {
                settings.captureModelSettings(providerIds)
            } else null
            val appSettings = if (module == BackupModuleId.APP_SETTINGS) {
                settings.captureAppSettings()
            } else null
            val approvalEvidence = if (module == BackupModuleId.APP_SETTINGS) {
                exportEvidence(context)
            } else null
            val miniAppDbs = if (module == BackupModuleId.NEXO_PLUGINS) {
                LogicalSqlSnapshot.dumpMiniAppDatabases(File(filesDir, "plugin2/data"))
            } else emptyList()

            payloads[module] = SwitchPhoneModulePayload(
                moduleId = module.wireId,
                tables = tables,
                prefs = prefs,
                modelSettings = modelSettings,
                appSettings = appSettings,
                approvalEvidence = approvalEvidence,
                miniAppDatabases = miniAppDbs,
                resourceRoots = layout.resourceRoots(filesDir, module, includeNotepad),
                browserBookmarks = if (module == BackupModuleId.APP_SETTINGS) SwitchPhoneBookmarks.capture(filesDir) else null,
            ).also { verifier.verifyLibraryData(module, it, SWITCH_BACKUP_SCHEMA_VERSION) }
        }

        val modelsTables = coreTablesByModule[BackupModuleId.MODELS_AND_CREDENTIALS].orEmpty()
        val convTables = coreTablesByModule[BackupModuleId.CONVERSATIONS_AND_BRANCHES].orEmpty()
        val memoryFileBytes = if (BackupModuleId.MEMORY_AND_PERSONA in orderedModules) {
            var bytes = 0L
            NexoBackupFileTree.walk(filesDir, listOf("memory"), emptySet()) { _, attrs ->
                if (attrs.isRegularFile) bytes += attrs.size()
            }
            bytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        } else 0

        return CapturedModules(
            payloads = payloads,
            providerCount = modelsTables.firstOrNull { it.table == "model_providers" }?.rows?.size ?: 0,
            modelCount = modelsTables.firstOrNull { it.table == "provider_models" }?.rows?.size ?: 0,
            conversationCount = convTables.firstOrNull { it.table == "conversations" }?.rows?.size ?: 0,
            messageCount = convTables.firstOrNull { it.table == "conversation_messages" }?.rows?.size ?: 0,
            memoryBytes = memoryFileBytes,
            characterCount = convTables.firstOrNull { it.table == "roleplay_characters" }?.rows?.size ?: 0,
        )
    }

    /**
     * Cross-process WAL-safe snapshot of `nexo_a2a.db` (shared with `:a2a`).
     * Configures a generous `busy_timeout`, requests a non-blocking `PASSIVE` WAL checkpoint,
     * reads inside a read-only transaction, and retries with bounded backoff if `:a2a` is busy.
     */
    private suspend fun captureA2ATablesWithRetry(context: Context): List<LogicalTableSnapshot> {
        val tables = layout.a2aTablesInInsertOrder(BackupModuleId.SKILLS_AND_MCP)
        val a2aDb = openA2A(context)
        val retryDelaysMs = longArrayOf(150L, 350L, 750L, 1_500L)
        var lastError: Throwable? = null
        for (attempt in 0..retryDelaysMs.size) {
            currentCoroutineContext().ensureActive()
            try {
                return snapshotA2ADatabase(a2aDb, tables)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (locked: SQLiteDatabaseLockedException) {
                lastError = locked
                if (attempt < retryDelaysMs.size) {
                    AndroidAgentLogger.warn(
                        "A2A database locked during backup export (attempt=${attempt + 1}), retrying in ${retryDelaysMs[attempt]}ms",
                    )
                    delay(retryDelaysMs[attempt])
                }
            } catch (sqliteError: SQLiteException) {
                if (!isSqliteBusyOrLocked(sqliteError) || attempt >= retryDelaysMs.size) throw sqliteError
                lastError = sqliteError
                AndroidAgentLogger.warn(
                    "A2A database busy during backup export (attempt=${attempt + 1}), retrying in ${retryDelaysMs[attempt]}ms",
                )
                delay(retryDelaysMs[attempt])
            }
        }
        throw NexoBackupException("A2A 数据库正忙，请稍后重试备份", lastError)
    }

    private fun snapshotA2ADatabase(
        a2aDb: RoomDatabase,
        tables: List<String>,
    ): List<LogicalTableSnapshot> {
        val sqlite = a2aDb.openHelper.readableDatabase
        runCatching { sqlite.query("PRAGMA busy_timeout = 5000").use { it.moveToFirst() } }
        runCatching {
            sqlite.query("PRAGMA wal_checkpoint(PASSIVE)").use { cursor ->
                if (cursor.moveToFirst() && cursor.columnCount >= 3) {
                    val busy = cursor.getInt(0)
                    if (busy != 0) {
                        AndroidAgentLogger.warn(
                            "A2A WAL passive checkpoint deferred (busy=$busy log=${cursor.getInt(1)} checkpointed=${cursor.getInt(2)})",
                        )
                    }
                }
            }
        }
        sqlite.beginTransactionReadOnly()
        return try {
            val result = LogicalSqlSnapshot.dumpTables(
                db = sqlite,
                databaseName = ProcessOwnership.A2A_DB_NAME,
                tables = tables,
            )
            sqlite.setTransactionSuccessful()
            result
        } finally {
            sqlite.endTransaction()
        }
    }

    private fun isSqliteBusyOrLocked(error: SQLiteException): Boolean {
        val msg = error.message.orEmpty().lowercase()
        return "locked" in msg || "busy" in msg
    }

    internal data class CapturedModules(
        val payloads: Map<BackupModuleId, SwitchPhoneModulePayload>,
        val providerCount: Int,
        val modelCount: Int,
        val conversationCount: Int,
        val messageCount: Int,
        val memoryBytes: Int,
        val characterCount: Int,
    )
}
