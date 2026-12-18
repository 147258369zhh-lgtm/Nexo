package io.github.mangi.nexo.application.backup

import android.content.Context
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.ApprovalPreferenceBackupTransfer
import io.github.mangi.nexo.agent.control.SettingsGrantStore
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.core.safeStackTrace
import io.github.mangi.nexo.data.repository.NexoBackupCompression
import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.data.repository.NexoBackupFileTree
import io.github.mangi.nexo.data.repository.NexoBackupJsonStreams
import io.github.mangi.nexo.data.repository.NexoBackupSummary
import io.github.mangi.nexo.data.repository.ProviderApiKeyCipher
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoAutomationDatabase
import io.github.mangi.nexo.storage.NexoCoreDatabase
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

/**
 * Inspects, stages, and transactionally applies switch-phone modular backups under [NexoRestoreLock].
 */
internal object SwitchPhoneBackupRestorer {
    private val json = NexoBackupJsonStreams.json

    suspend fun inspect(
        context: Context,
        input: InputStream,
        encrypted: Boolean,
        onPhase: (String) -> Unit = {},
    ): NexoBackupSummary = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val temp = File(appContext.cacheDir, "nexo-switch-inspect-${UUID.randomUUID()}").apply {
            if (!mkdirs()) throw IOException("无法创建备份校验目录")
        }
        try {
            onPhase("extract")
            val outerContext = currentCoroutineContext()
            val secretBytes = SwitchPhoneBackupVerifier.extractArchive(input, temp, outerContext::ensureActive)
            val manifest = try {
                onPhase("verify_manifest")
                SwitchPhoneBackupVerifier.readAndVerifyManifest(
                    directory = temp,
                    expectedEncrypted = encrypted,
                    inMemorySecrets = secretBytes,
                    allowMissingSecrets = false,
                )
            } finally {
                secretBytes?.fill(0)
            }
            onPhase("validate_logical_data")
            SwitchPhoneBackupVerifier.verifyModulePayloads(temp, manifest)
            onPhase("inspect_complete")
            SwitchPhoneBackupVerifier.summaryFromManifest(manifest, restartRequired = false)
        } finally {
            NexoBackupFileTree.delete(temp)
        }
    }

    suspend fun stage(
        context: Context,
        input: InputStream,
        encrypted: Boolean,
        safetyPassword: String?,
        onPhase: (String) -> Unit = {},
        providerKeyCipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context),
        secretsWrapper: RestoreSecretsKeystoreWrapper = RestoreSecretsKeystoreWrapper.default(),
        secretStores: BackupSecretStores = BackupSecretStores.default(context, providerKeyCipher),
    ): NexoBackupSummary = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val outerContext = currentCoroutineContext()
        NexoRestoreLock.withExclusiveLockSuspend(appContext) {
            if (NexoRestoreLock.readState(appContext) != null) {
                throw NexoBackupException("有待应用的恢复，请先重启完成恢复")
            }
            val control = NexoRestoreLock.controlDir(appContext).apply { mkdirs() }
            val staged = NexoRestoreLock.stagedDir(appContext)
            val stagedSecrets = NexoRestoreLock.stagedSecretsFile(appContext)
            val safetyTemp = File(control, "pre-restore.tmp")
            var publishing = false
            try {
                NexoBackupFileTree.delete(staged)
                Files.deleteIfExists(stagedSecrets.toPath())
                if (!staged.mkdirs()) throw IOException("无法创建恢复暂存目录")
                onPhase("extract")
                val secretBytes = SwitchPhoneBackupVerifier.extractArchive(input, staged, outerContext::ensureActive)
                val manifest = try {
                    onPhase("verify_manifest")
                    val verified = SwitchPhoneBackupVerifier.readAndVerifyManifest(
                        directory = staged,
                        expectedEncrypted = encrypted,
                        inMemorySecrets = secretBytes,
                        allowMissingSecrets = false,
                    )
                    if (secretBytes != null) {
                        SwitchPhoneRestoreRollback.stageEncryptedSecrets(
                            secretBytes,
                            stagedSecrets,
                            secretStores.providerKeyCipher,
                            secretsWrapper,
                        )
                    }
                    verified
                } finally {
                    secretBytes?.fill(0)
                }
                onPhase("validate_logical_data")
                SwitchPhoneBackupVerifier.verifyModulePayloads(staged, manifest)

                onPhase("safety_snapshot")
                val safetyTarget = File(control, "pre-restore.nexo-backup")
                Files.deleteIfExists(safetyTemp.toPath())
                runCatching {
                    val modulesToSnapshot = manifest.resolvedModules()
                    val effectiveModules = if (safetyPassword != null) modulesToSnapshot else {
                        modulesToSnapshot.filterNot {
                            SwitchPhoneBackupScanner.requiresPasswordForSelection(appContext, setOf(it))
                        }.toSet()
                    }
                    if (effectiveModules.isNotEmpty()) {
                        safetyTemp.outputStream().buffered().use { out ->
                            SwitchPhoneBackupExporter.export(
                                context = appContext,
                                output = out,
                                selectedModules = effectiveModules,
                                password = safetyPassword,
                                includeNotepad = manifest.includeNotepad,
                                compression = NexoBackupCompression.FAST,
                                providerKeyCipher = secretStores.providerKeyCipher,
                                secretStores = secretStores,
                            )
                        }
                        SwitchPhoneRestoreRollback.moveReplacing(safetyTemp, safetyTarget)
                    }
                }

                onPhase("stage_restore")
                outerContext.ensureActive()
                publishing = true
                NexoRestoreLock.writeState(appContext, NexoRestoreLock.STATE_PENDING)
                NexoRestoreLock.clearResult(appContext)
                AndroidAgentLogger.info(
                    "Switch-phone backup staged: modules=${manifest.selectedModules.size} entries=${manifest.entries.size}",
                )
                SwitchPhoneBackupVerifier.summaryFromManifest(manifest, restartRequired = true)
            } catch (failure: Throwable) {
                if (failure is CancellationException || failure is Error) throw failure
                if (failure is NexoBackupException) throw failure
                throw NexoBackupException("换机备份导入失败，现有数据未替换", failure)
            } finally {
                if (!publishing) {
                    NexoBackupFileTree.delete(staged)
                    Files.deleteIfExists(stagedSecrets.toPath())
                }
                Files.deleteIfExists(safetyTemp.toPath())
            }
        }
    }

    /** Called from Application.onCreate before Room/DataStore consumers start. */
    fun applyPendingRestore(context: Context): Boolean {
        val appContext = context.applicationContext
        return NexoRestoreLock.withExclusiveLock(appContext) {
            val control = NexoRestoreLock.controlDir(appContext)
            val staged = NexoRestoreLock.stagedDir(appContext)
            val rollback = NexoRestoreLock.rollbackDir(appContext)
            val journalFile = File(control, SwitchPhoneRestoreRollback.ROLLBACK_JOURNAL_NAME)
            val state = NexoRestoreLock.readState(appContext)

            if (state == NexoRestoreLock.STATE_APPLYING) {
                return@withExclusiveLock runCatching {
                    SwitchPhoneRestoreRollback.rollbackFromJournal(appContext, rollback, journalFile)
                    cleanupAllControlArtifacts(appContext, keepSecrets = false)
                    NexoRestoreLock.writeResult(appContext, "上次恢复被中断，已回退到恢复前的数据")
                    false
                }.getOrElse {
                    AndroidAgentLogger.error("Interrupted restore rollback failed: type=${it.safeLogType()}\n${it.safeStackTrace()}")
                    false
                }
            }
            if (state == NexoRestoreLock.STATE_COMMITTED) {
                cleanupAllControlArtifacts(appContext, keepSecrets = true)
                NexoRestoreLock.writeResult(appContext, "完整备份已恢复")
                return@withExclusiveLock true
            }
            if (state != NexoRestoreLock.STATE_PENDING) return@withExclusiveLock false

            // Never delete an existing rollback directory while STATE_PENDING still has an
            // unfinished rollback journal (or rescued files from an interrupted prior attempt).
            if (NexoRestoreLock.readControl(journalFile) != null) {
                return@withExclusiveLock runCatching {
                    SwitchPhoneRestoreRollback.rollbackFromJournal(appContext, rollback, journalFile)
                    cleanupAllControlArtifacts(appContext, keepSecrets = false)
                    NexoRestoreLock.writeResult(appContext, "上次恢复准备被中断，已保留恢复前的数据")
                    false
                }.getOrElse {
                    AndroidAgentLogger.error(
                        "Interrupted pending rollback recovery failed: type=${it.safeLogType()}\n${it.safeStackTrace()}",
                    )
                    false
                }
            }
            if (rollback.exists()) {
                runCatching {
                    SwitchPhoneRestoreRollback.rescueMissingLiveUnitsFromUnjournaledRollback(appContext, rollback)
                }.onFailure {
                    AndroidAgentLogger.error(
                        "Failed to rescue unjournaled rollback files before cleanup: type=${it.safeLogType()}\n${it.safeStackTrace()}",
                    )
                    return@withExclusiveLock false
                }
            }

            val manifest = runCatching {
                SwitchPhoneBackupVerifier.readAndVerifyManifest(
                    directory = staged,
                    expectedEncrypted = null,
                    inMemorySecrets = null,
                    allowMissingSecrets = true,
                ).also { SwitchPhoneBackupVerifier.verifyModulePayloads(staged, it) }
            }.getOrElse { failure ->
                cleanupAllControlArtifacts(appContext, keepSecrets = false)
                NexoRestoreLock.writeResult(appContext, "备份校验未通过，现有数据已保留")
                AndroidAgentLogger.error("Pending switch-phone restore failed validation: type=${failure.safeLogType()}")
                return@withExclusiveLock false
            }

            val selectedModules = manifest.resolvedModules()
            val payloads = selectedModules.associateWith { module ->
                val file = File(staged, SwitchPhoneModuleLayout.modulePayloadEntry(module))
                json.decodeFromString<SwitchPhoneModulePayload>(file.readText(Charsets.UTF_8))
            }

            var preparingJournal = false
            var mutationStarted = false
            var commitPublished = false
            try {
                val localApprovalBlockers = if (BackupModuleId.APP_SETTINGS in selectedModules) {
                    ApprovalPreferenceBackupTransfer.localBlockersBeforeFullRestore(appContext)
                } else null

                NexoBackupFileTree.delete(rollback)
                check(rollback.mkdirs()) { "无法创建恢复回滚目录" }
                DatabaseRegistry.closeAllForRestore()

                preparingJournal = true
                val journal = SwitchPhoneRestoreRollback.captureRollbackSnapshot(
                    appContext,
                    rollback,
                    staged,
                    selectedModules,
                    payloads,
                    manifest.includeNotepad,
                )
                NexoRestoreLock.writeControl(journalFile, json.encodeToString(journal))
                NexoRestoreLock.writeState(appContext, NexoRestoreLock.STATE_APPLYING)
                preparingJournal = false
                mutationStarted = true

                SwitchPhoneRestoreRollback.clearLiveResourceUnits(appContext, journal)
                applyLogicalDatabases(appContext, selectedModules, payloads, manifest.includeNotepad)
                applySelectedResources(appContext, staged, manifest, selectedModules)
                payloads[BackupModuleId.APP_SETTINGS]?.browserBookmarks?.let {
                    SwitchPhoneBookmarks.restore(appContext.filesDir, it)
                }
                payloads.values.forEach { payload ->
                    payload.prefs.forEach { SwitchPhoneModuleLayout.restoreSharedPreferences(appContext, it) }
                }
                if (BackupModuleId.NEXO_PLUGINS in selectedModules) {
                    val pluginDbs = payloads[BackupModuleId.NEXO_PLUGINS]?.miniAppDatabases.orEmpty()
                    LogicalSqlSnapshot.restoreMiniAppDatabases(File(appContext.filesDir, "plugin2/data"), pluginDbs)
                }
                if (BackupModuleId.APP_SETTINGS in selectedModules) {
                    val evidence = payloads[BackupModuleId.APP_SETTINGS]?.approvalEvidence
                    val approvalStore = ApprovalLearningStore(appContext)
                    approvalStore.restoreEvidence(
                        backup = evidence ?: approvalStore.exportEvidence(),
                        clearRuntimeState = true,
                        localBlockers = localApprovalBlockers,
                    )
                    SettingsGrantStore(appContext).invalidateAfterBackupRestore()
                }
                stageAndTryApplySettingsDataStore(appContext, selectedModules, payloads)
                if (BackupModuleId.CONVERSATIONS_AND_BRANCHES in selectedModules ||
                    BackupModuleId.SKILLS_AND_MCP in selectedModules
                ) {
                    NexoBackupFileTree.delete(File(appContext.noBackupFilesDir, "mcp-continuations"))
                }
                clearWorkManagerDatabases(appContext)

                NexoRestoreLock.writeState(appContext, NexoRestoreLock.STATE_COMMITTED) { commitPublished = true }
                runCatching { cleanupAllControlArtifacts(appContext, keepSecrets = true) }
                runCatching { NexoRestoreLock.writeResult(appContext, "完整备份已恢复") }
                AndroidAgentLogger.info("Switch-phone modular restore applied: modules=${manifest.selectedModules}")
                true
            } catch (failure: Throwable) {
                if (commitPublished) throw failure
                if (preparingJournal) {
                    // Snapshot capture is non-destructive; live filesDir, DBs, and prefs remain untouched.
                    runCatching { cleanupAllControlArtifacts(appContext, keepSecrets = false) }
                        .onFailure(failure::addSuppressed)
                    AndroidAgentLogger.error(
                        "Switch-phone restore snapshot preparation failed: type=${failure.safeLogType()}\n${failure.safeStackTrace()}",
                    )
                    runCatching { NexoRestoreLock.writeResult(appContext, "恢复准备失败，现有数据已完整保留") }
                    throw failure
                }
                val rolledBack = !mutationStarted || runCatching {
                    SwitchPhoneRestoreRollback.rollbackFromJournal(appContext, rollback, journalFile)
                }.onFailure(failure::addSuppressed).isSuccess
                if (rolledBack) cleanupAllControlArtifacts(appContext, keepSecrets = false)
                AndroidAgentLogger.error("Switch-phone restore failed: type=${failure.safeLogType()}\n${failure.safeStackTrace()}")
                runCatching { NexoRestoreLock.writeResult(appContext, "恢复失败，已尝试回退，请检查数据或使用恢复前快照") }
                throw failure
            }
        }
    }

    /**
     * Idempotent startup completion step that finishes deferred SettingsDataStore apply and
     * re-encrypts Keystore-wrapped staged secrets under [NexoRestoreLock]. Safe to await
     * sequentially from Application.onCreate() or call repeatedly; surfaces failures cleanly.
     */
    suspend fun restorePortableSecretsAfterStartup(
        context: Context,
        providerKeyCipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context),
        secretsWrapper: RestoreSecretsKeystoreWrapper = RestoreSecretsKeystoreWrapper.default(),
        secretStores: BackupSecretStores = BackupSecretStores.default(context, providerKeyCipher),
    ) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val pendingFile = NexoRestoreLock.pendingSettingsFile(appContext)
        val secretsFile = NexoRestoreLock.stagedSecretsFile(appContext)
        if (NexoRestoreLock.readControl(pendingFile) == null && !secretsFile.isFile) {
            return@withContext
        }
        NexoRestoreLock.withExclusiveLockSuspend(appContext) {
            var settingsFailure: Throwable? = null
            var secretsFailure: Throwable? = null
            try {
                applyPendingSettingsIfReady(appContext, bestEffort = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                settingsFailure = failure
                AndroidAgentLogger.error(
                    "Switch-phone deferred settings restore failed: type=${failure.safeLogType()}\n${failure.safeStackTrace()}",
                )
            }
            if (secretsFile.isFile) {
                try {
                    SwitchPhoneRestoreRollback.applyStagedSecretsBundle(
                        context = appContext,
                        secretsFile = secretsFile,
                        providerKeyCipher = secretStores.providerKeyCipher,
                        secretsWrapper = secretsWrapper,
                        secretStores = secretStores,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    secretsFailure = failure
                    AndroidAgentLogger.error(
                        "Switch-phone portable credential restore failed: type=${failure.safeLogType()}\n${failure.safeStackTrace()}",
                    )
                }
            }
            val primary = secretsFailure ?: settingsFailure
            if (primary != null) {
                if (secretsFailure != null && settingsFailure != null) {
                    secretsFailure.addSuppressed(settingsFailure)
                }
                runCatching {
                    NexoRestoreLock.writeResult(appContext, "备份数据已恢复，但部分设置或凭据未能自动恢复，请重新检查")
                }
                throw primary
            }
        }
    }

    private fun applyLogicalDatabases(
        context: Context,
        selectedModules: Set<BackupModuleId>,
        payloads: Map<BackupModuleId, SwitchPhoneModulePayload>,
        includeNotepad: Boolean,
    ) {
        val coreModules = BackupModuleId.entries.filter {
            it in selectedModules && SwitchPhoneModuleLayout.coreTablesInInsertOrder(it, includeNotepad).isNotEmpty()
        }
        if (coreModules.isNotEmpty()) {
            val coreDb = NexoCoreDatabase.get(context)
            inSqliteTransaction(coreDb.openHelper.writableDatabase) { sqlite ->
                val snapshots = coreModules.flatMap { module ->
                    payloads[module]?.tables.orEmpty().filter { it.database == DatabaseRegistry.CORE_DB_NAME }
                }
                // v1 snapshots predate the knowledge library. Missing tables and explicitly
                // empty tables have different restore semantics.
                val present = snapshots.mapTo(hashSetOf()) { it.table }
                val tablesToClear = coreModules.flatMap {
                    SwitchPhoneModuleLayout.coreTablesInInsertOrder(it, includeNotepad)
                }.filter { it in present }.reversed()
                LogicalSqlSnapshot.restoreTables(sqlite, tablesToClear, snapshots)
                if ("kb_documents" in present) SwitchPhoneKnowledge.rebuild(sqlite, snapshots)
            }
        }
        if (BackupModuleId.TASKS_AND_AUTOMATION in selectedModules) {
            val autoDb = NexoAutomationDatabase.get(context)
            inSqliteTransaction(autoDb.openHelper.writableDatabase) { sqlite ->
                val tablesToClear = SwitchPhoneModuleLayout
                    .automationTablesInInsertOrder(BackupModuleId.TASKS_AND_AUTOMATION).reversed()
                val snapshots = payloads[BackupModuleId.TASKS_AND_AUTOMATION]?.tables.orEmpty()
                    .filter {
                        it.database == DatabaseRegistry.AUTOMATION_DB_NAME &&
                            it.table !in SwitchPhoneModuleLayout.EPHEMERAL_LEASE_TABLES
                    }
                LogicalSqlSnapshot.restoreTables(sqlite, tablesToClear, snapshots)
                sanitizeRestoredAutomationExecutionState(sqlite)
            }
        }
        if (BackupModuleId.SKILLS_AND_MCP in selectedModules) {
            val a2aDb = A2ADatabase.get(context)
            inSqliteTransaction(a2aDb.openHelper.writableDatabase) { sqlite ->
                val tablesToClear = SwitchPhoneModuleLayout
                    .a2aTablesInInsertOrder(BackupModuleId.SKILLS_AND_MCP).reversed()
                val snapshots = payloads[BackupModuleId.SKILLS_AND_MCP]?.tables.orEmpty()
                    .filter { it.database == DatabaseRegistry.A2A_DB_NAME }
                LogicalSqlSnapshot.restoreTables(sqlite, tablesToClear, snapshots)
            }
        }
    }

    private fun sanitizeRestoredAutomationExecutionState(sqlite: androidx.sqlite.db.SupportSQLiteDatabase) {
        val nowMs = System.currentTimeMillis()
        val reason = "换机恢复已中断旧设备上运行中的任务"
        val existing = buildSet {
            sqlite.query(
                "SELECT name FROM sqlite_master WHERE type = 'table' " +
                    "AND name IN ('job_leases', 'agent_task_leases', 'job_records', 'agent_task_runs')",
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    cursor.getString(0)?.let(::add)
                }
            }
        }
        if ("job_leases" in existing) {
            sqlite.execSQL("DELETE FROM \"job_leases\"")
        }
        if ("agent_task_leases" in existing) {
            sqlite.execSQL("DELETE FROM \"agent_task_leases\"")
        }
        if ("job_records" in existing) {
            sqlite.execSQL(
                "UPDATE \"job_records\" " +
                    "SET state = 'interrupted', owner_id = NULL, error_code = 'RESTORE_INTERRUPTED', " +
                    "    error_message = ?, finished_at = COALESCE(finished_at, ?), updated_at = ? " +
                    "WHERE LOWER(state) IN ('leased', 'running')",
                arrayOf<Any>(reason, nowMs, nowMs),
            )
        }
        if ("agent_task_runs" in existing) {
            sqlite.execSQL(
                "UPDATE \"agent_task_runs\" " +
                    "SET state = 'FAILED', local_run_id = NULL, error_code = 'RESTORE_INTERRUPTED', " +
                    "    error_message = ?, finished_at = COALESCE(finished_at, ?), updated_at = ? " +
                    "WHERE LOWER(state) IN ('leased', 'running')",
                arrayOf<Any>(reason, nowMs, nowMs),
            )
        }
    }

    private inline fun inSqliteTransaction(
        db: androidx.sqlite.db.SupportSQLiteDatabase,
        block: (androidx.sqlite.db.SupportSQLiteDatabase) -> Unit,
    ) {
        db.beginTransaction()
        try {
            block(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun applySelectedResources(
        context: Context,
        staged: File,
        manifest: SwitchPhoneBackupManifest,
        selectedModules: Set<BackupModuleId>,
    ) {
        val filesDir = context.filesDir
        val workspaceDir = TerminalPrivateStorage.workspace(filesDir)
        selectedModules.forEach { module ->
            val prefix = SwitchPhoneModuleLayout.resourceEntryPrefix(module)
            manifest.entries.filter { it.moduleId == module.wireId && it.path.startsWith(prefix) }.forEach { entry ->
                val rel = entry.path.removePrefix(prefix)
                val destination = if (module == BackupModuleId.WORKSPACE_FILES &&
                    (rel == "workspace" || rel.startsWith("workspace/"))
                ) {
                    File(workspaceDir, rel.removePrefix("workspace").trimStart('/'))
                } else {
                    File(filesDir, rel)
                }
                destination.parentFile?.mkdirs()
                NexoBackupFileTree.requireSafeParents(context.dataDir, destination.toPath())
                SwitchPhoneRestoreRollback.moveReplacing(File(staged, entry.path), destination)
                NexoBackupFileTree.setMode(destination.toPath(), entry.mode)
            }
        }
    }

    private fun stageAndTryApplySettingsDataStore(
        context: Context,
        selectedModules: Set<BackupModuleId>,
        payloads: Map<BackupModuleId, SwitchPhoneModulePayload>,
    ) {
        val modelSettings = if (BackupModuleId.MODELS_AND_CREDENTIALS in selectedModules) {
            payloads[BackupModuleId.MODELS_AND_CREDENTIALS]?.modelSettings
        } else null
        val appSettings = if (BackupModuleId.APP_SETTINGS in selectedModules) {
            payloads[BackupModuleId.APP_SETTINGS]?.appSettings
        } else null
        if (modelSettings == null && appSettings == null) return
        val pendingFile = NexoRestoreLock.pendingSettingsFile(context)
        NexoRestoreLock.writeControl(
            pendingFile,
            json.encodeToString(PendingStartupSettingsRestore(modelSettings, appSettings)),
        )
        runBlocking { applyPendingSettingsIfReady(context, bestEffort = true) }
    }

    private suspend fun applyPendingSettingsIfReady(context: Context, bestEffort: Boolean) {
        val pendingFile = NexoRestoreLock.pendingSettingsFile(context)
        val raw = NexoRestoreLock.readControl(pendingFile) ?: return
        val pending = try {
            json.decodeFromString<PendingStartupSettingsRestore>(raw)
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            if (bestEffort) return
            throw IOException("无法解析待恢复的应用设置快照", failure)
        }
        try {
            pending.modelSettings?.let { SwitchPhoneModuleLayout.applyModelSettings(it) }
            pending.appSettings?.let { SwitchPhoneModuleLayout.applyAppSettings(it) }
            NexoRestoreLock.deleteControl(pendingFile)
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            if (bestEffort) return
            throw IOException("无法写入待恢复的应用设置", failure)
        }
    }

    private fun cleanupAllControlArtifacts(context: Context, keepSecrets: Boolean) {
        val control = NexoRestoreLock.controlDir(context)
        NexoBackupFileTree.delete(NexoRestoreLock.stagedDir(context))
        NexoBackupFileTree.delete(NexoRestoreLock.rollbackDir(context))
        NexoRestoreLock.deleteControl(File(control, SwitchPhoneRestoreRollback.ROLLBACK_JOURNAL_NAME))
        NexoRestoreLock.deleteState(context)
        if (!keepSecrets) {
            Files.deleteIfExists(NexoRestoreLock.stagedSecretsFile(context).toPath())
            NexoRestoreLock.deleteControl(NexoRestoreLock.pendingSettingsFile(context))
        }
    }

    private fun clearWorkManagerDatabases(context: Context) {
        listOf(context.noBackupFilesDir, File(context.dataDir, "databases")).forEach { parent ->
            listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
                Files.deleteIfExists(File(parent, "androidx.work.workdb$suffix").toPath())
            }
        }
    }
}
