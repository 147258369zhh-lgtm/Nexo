package io.github.mangi.nexo.application.backup

import android.content.Context
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.ApprovalPreferenceBackupTransfer
import io.github.mangi.nexo.agent.control.SettingsGrantStore
import io.github.mangi.nexo.agent.memory.MemoryLexicalIndex
import io.github.mangi.nexo.agent.memory.kb.KnowledgeBaseRepository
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
    private val verifier = SwitchPhoneBackupVerifier(
        SwitchPhoneModuleLayout.archive, json, DatabaseRegistry::currentVersions, SwitchPhoneModuleLayout.payloadVerifier::verifySecrets,
    )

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
            val secretBytes = verifier.extractArchive(input, temp, outerContext::ensureActive)
            val manifest = try {
                onPhase("verify_manifest")
                verifier.readAndVerifyManifest(
                    directory = temp,
                    expectedEncrypted = encrypted,
                    inMemorySecrets = secretBytes,
                    allowMissingSecrets = false,
                )
            } finally {
                secretBytes?.fill(0)
            }
            onPhase("validate_logical_data")
            SwitchPhoneModuleLayout.payloadVerifier.readVerified(appContext.filesDir, temp, manifest)
            onPhase("inspect_complete")
            verifier.summaryFromManifest(manifest, restartRequired = false)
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
            SwitchPhoneRestoreStage.publish(appContext, onPhase) { staged, incomingSecrets, safetyTemp ->
                onPhase("extract")
                val secretBytes = verifier.extractArchive(input, staged, outerContext::ensureActive)
                val manifest = try {
                    onPhase("verify_manifest")
                    val verified = verifier.readAndVerifyManifest(
                        directory = staged,
                        expectedEncrypted = encrypted,
                        inMemorySecrets = secretBytes,
                        allowMissingSecrets = false,
                    )
                    if (secretBytes != null) {
                        SwitchPhoneRestoreRollback.stageEncryptedSecrets(
                            secretBytes,
                            incomingSecrets,
                            secretStores.providerKeyCipher,
                            secretsWrapper,
                        )
                    }
                    verified
                } finally {
                    secretBytes?.fill(0)
                }
                onPhase("validate_logical_data")
                SwitchPhoneModuleLayout.payloadVerifier.readVerified(appContext.filesDir, staged, manifest)

                onPhase("safety_snapshot")
                val safetyTarget = File(NexoRestoreLock.controlDir(appContext), "pre-restore.nexo-backup")
                Files.deleteIfExists(safetyTemp.toPath())
                try {
                    outerContext.ensureActive()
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
                        outerContext.ensureActive()
                        NexoBackupFileTree.moveReplacing(safetyTemp, safetyTarget)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    // The rollback journal is mandatory. This extra user-exportable copy is best effort.
                    AndroidAgentLogger.warn("Pre-restore export unavailable: type=" + failure.safeLogType())
                }
                manifest
            }.let { verifier.summaryFromManifest(it, restartRequired = true) }
        }
    }

    /** Called from Application.onCreate before Room/DataStore consumers start. */
    fun applyPendingRestore(context: Context): Boolean {
        val appContext = context.applicationContext
        return NexoRestoreLock.withExclusiveLock(appContext) {
            val control = NexoRestoreLock.controlDir(appContext)
            val staged = NexoRestoreLock.stagedDir(appContext)
            val rollback = NexoRestoreLock.rollbackDir(appContext)
            val journalFile = File(control, SwitchPhoneRollbackFiles.ROLLBACK_JOURNAL_NAME)
            val state = NexoRestoreLock.readState(appContext)

            if (state == NexoRestoreLock.STATE_APPLYING) {
                return@withExclusiveLock runCatching {
                    SwitchPhoneRestoreRollback.rollbackFromJournal(appContext, rollback, journalFile)
                    SwitchPhoneRestoreStage.cleanup(appContext, keepSecrets = false)
                    NexoRestoreLock.writeResult(appContext, "上次恢复被中断，已回退到恢复前的数据")
                    false
                }.getOrElse {
                    AndroidAgentLogger.error("Interrupted restore rollback failed: type=${it.safeLogType()}\n${it.safeStackTrace()}")
                    false
                }
            }
            if (state == NexoRestoreLock.STATE_COMMITTED) {
                SwitchPhoneRestoreStage.cleanup(appContext, keepSecrets = true)
                NexoRestoreLock.writeResult(appContext, "完整备份已恢复")
                return@withExclusiveLock true
            }
            if (state == null) {
                SwitchPhoneRestoreStage.recoverUnpublished(appContext)
                return@withExclusiveLock false
            }
            if (state != NexoRestoreLock.STATE_PENDING) return@withExclusiveLock false

            // Never delete an existing rollback directory while STATE_PENDING still has an
            // unfinished rollback journal (or rescued files from an interrupted prior attempt).
            if (NexoRestoreLock.readControl(journalFile) != null) {
                return@withExclusiveLock runCatching {
                    SwitchPhoneRestoreRollback.rollbackFromJournal(appContext, rollback, journalFile)
                    SwitchPhoneRestoreStage.cleanup(appContext, keepSecrets = false)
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
                    SwitchPhoneRollbackFiles.rescueMissingLiveUnitsFromUnjournaledRollback(appContext, rollback)
                }.onFailure {
                    AndroidAgentLogger.error(
                        "Failed to rescue unjournaled rollback files before cleanup: type=${it.safeLogType()}\n${it.safeStackTrace()}",
                    )
                    return@withExclusiveLock false
                }
            }

            val payloads = linkedMapOf<BackupModuleId, SwitchPhoneModulePayload>()
            val manifest = runCatching {
                verifier.readAndVerifyManifest(
                    directory = staged,
                    expectedEncrypted = null,
                    inMemorySecrets = null,
                    allowMissingSecrets = true,
                ).also { verified ->
                    val expectedSecrets = verified.entries.any { it.path == SWITCH_SECRETS_ENTRY }
                    val secrets = NexoRestoreLock.stagedSecretsFile(appContext).toPath()
                    if (expectedSecrets != Files.isRegularFile(secrets, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        throw NexoBackupException("备份凭据暂存文件与清单不一致")
                    }
                    SwitchPhoneModuleLayout.payloadVerifier.readVerified(appContext.filesDir, staged, verified) { module, data ->
                        payloads[module] = data
                    }
                }
            }.getOrElse { failure ->
                SwitchPhoneRestoreStage.cleanup(appContext, keepSecrets = false)
                NexoRestoreLock.writeResult(appContext, "备份校验未通过，现有数据已保留")
                AndroidAgentLogger.error("Pending switch-phone restore failed validation: type=${failure.safeLogType()}")
                return@withExclusiveLock false
            }

            val selectedModules = manifest.resolvedModules()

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

                SwitchPhoneRollbackFiles.clearLiveResourceUnits(appContext, journal)
                applyLogicalDatabases(appContext, selectedModules, payloads, manifest.includeNotepad)
                SwitchPhoneRestoreStage.applySelectedResources(appContext, staged, manifest, journal, SwitchPhoneModuleLayout.archive)
                payloads[BackupModuleId.APP_SETTINGS]?.browserBookmarks?.let {
                    SwitchPhoneBookmarks.restore(appContext.filesDir, it)
                }
                payloads.values.forEach { payload ->
                    payload.prefs.forEach { LogicalPreferences.restoreSharedPreferences(appContext, it) }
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
                stageSettingsDataStore(appContext, selectedModules, payloads)
                if (BackupModuleId.CONVERSATIONS_AND_BRANCHES in selectedModules ||
                    BackupModuleId.SKILLS_AND_MCP in selectedModules
                ) {
                    NexoBackupFileTree.delete(File(appContext.noBackupFilesDir, "mcp-continuations"))
                }
                clearWorkManagerDatabases(appContext)

                NexoRestoreLock.writeState(appContext, NexoRestoreLock.STATE_COMMITTED) { commitPublished = true }
                runBlocking { applyPendingSettingsIfReady(appContext, bestEffort = true) }
                runCatching { SwitchPhoneRestoreStage.cleanup(appContext, keepSecrets = true) }
                runCatching { NexoRestoreLock.writeResult(appContext, "完整备份已恢复") }
                AndroidAgentLogger.info("Switch-phone modular restore applied: modules=${manifest.selectedModules}")
                true
            } catch (failure: Throwable) {
                if (commitPublished) throw failure
                if (preparingJournal) {
                    // Snapshot capture is non-destructive; live filesDir, DBs, and prefs remain untouched.
                    runCatching { SwitchPhoneRestoreStage.cleanup(appContext, keepSecrets = false) }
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
                if (rolledBack) SwitchPhoneRestoreStage.cleanup(appContext, keepSecrets = false)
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
            // A crashed staging operation can leave a complete secrets file before STATE_PENDING.
            // A failed rollback also keeps the original database live. Neither can consume new credentials.
            val state = NexoRestoreLock.readState(appContext)
            if (state != null || NexoRestoreLock.stagedDir(appContext).exists()) {
                return@withExclusiveLockSuspend
            }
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
    }

    private fun stageSettingsDataStore(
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

    private fun clearWorkManagerDatabases(context: Context) {
        listOf(context.noBackupFilesDir, File(context.dataDir, "databases")).forEach { parent ->
            listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
                Files.deleteIfExists(File(parent, "androidx.work.workdb$suffix").toPath())
            }
        }
    }
}
