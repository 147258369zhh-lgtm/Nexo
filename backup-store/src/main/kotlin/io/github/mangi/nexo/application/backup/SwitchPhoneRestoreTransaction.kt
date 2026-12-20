package io.github.mangi.nexo.application.backup

import android.content.Context
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.core.safeStackTrace
import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.data.repository.NexoBackupFileTree
import io.github.mangi.nexo.data.repository.NexoBackupJsonStreams
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import io.github.zhh_lgtm.nexo.approval.ApprovalPreferenceBackup
import io.github.zhh_lgtm.nexo.kernel.api.ProcessOwnership
import io.github.mangi.nexo.core.AgentLogger

/** Owns the startup lock and commit boundary. A published commit must never trigger rollback. */
internal class SwitchPhoneRestoreTransaction(
    private val layout: SwitchPhoneLayout,
    private val verifier: SwitchPhoneBackupVerifier,
    private val payloadVerifier: SwitchPhonePayloadVerifier,
    private val logger: AgentLogger,
    private val closeDatabases: () -> Unit,
    private val beforeSnapshot: () -> ((String) -> Unit)?,
    private val readBlockers: (Context) -> ApprovalPreferenceBackup,
    private val restoreApprovals: (Context, ApprovalPreferenceBackup?, ApprovalPreferenceBackup?) -> Unit,
    private val restoreDatabases: (Context, Set<BackupModuleId>, Map<BackupModuleId, SwitchPhoneModulePayload>, Boolean) -> Unit,
    private val exportRestoredNotebook: (Context, File, List<LogicalTableSnapshot>) -> Unit,
    private val stageSettingsDataStore: (Context, Set<BackupModuleId>, Map<BackupModuleId, SwitchPhoneModulePayload>) -> Unit,
    private val applyPendingSettingsIfReady: suspend (Context, Boolean) -> Unit,
) {
    private val json = NexoBackupJsonStreams.json

    fun applyPendingRestore(context: Context): Boolean {
        val appContext = context.applicationContext
        // A published state (including AtomicFile recovery) or a rescued retry must be
        // resolved before Room opens. Never delete or break another process's file lock.
        val stateFile = NexoRestoreLock.stateFile(appContext)
        if (!stateFile.exists() && !File(stateFile.path + ".bak").exists() &&
            !File(NexoRestoreLock.controlDir(appContext), "previous-retry").exists()
        ) return false
        return NexoRestoreLock.withExclusiveLock(appContext) {
            val control = NexoRestoreLock.controlDir(appContext)
            val staged = NexoRestoreLock.stagedDir(appContext)
            val rollback = NexoRestoreLock.rollbackDir(appContext)
            val journalFile = File(control, SwitchPhoneRollbackFiles.ROLLBACK_JOURNAL_NAME)
            val state = NexoRestoreLock.readState(appContext)

            if (state == NexoRestoreLock.STATE_APPLYING) {
                return@withExclusiveLock runCatching {
                    rollbackFromJournal(appContext, rollback, journalFile)
                    SwitchPhoneRestoreStage.cleanup(appContext, keepSecrets = false)
                    NexoRestoreLock.writeResult(appContext, "上次恢复被中断，已回退到恢复前的数据")
                    false
                }.getOrElse {
                    logger.error("Interrupted restore rollback failed: type=${it.safeLogType()}\n${it.safeStackTrace()}")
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
                    rollbackFromJournal(appContext, rollback, journalFile)
                    SwitchPhoneRestoreStage.cleanup(appContext, keepSecrets = false)
                    NexoRestoreLock.writeResult(appContext, "上次恢复准备被中断，已保留恢复前的数据")
                    false
                }.getOrElse {
                    logger.error(
                        "Interrupted pending rollback recovery failed: type=${it.safeLogType()}\n${it.safeStackTrace()}",
                    )
                    false
                }
            }
            if (rollback.exists()) {
                runCatching {
                    SwitchPhoneRollbackFiles.rescueMissingLiveUnitsFromUnjournaledRollback(appContext, rollback)
                }.onFailure {
                    logger.error(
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
                    payloadVerifier.readVerified(appContext.filesDir, staged, verified) { module, data ->
                        payloads[module] = data
                    }
                }
            }.getOrElse { failure ->
                SwitchPhoneRestoreStage.cleanup(appContext, keepSecrets = false)
                NexoRestoreLock.writeResult(appContext, "备份校验未通过，现有数据已保留")
                logger.error("Pending switch-phone restore failed validation: type=${failure.safeLogType()}")
                return@withExclusiveLock false
            }

            val selectedModules = manifest.resolvedModules()

            var preparingJournal = false
            var mutationStarted = false
            var commitPublished = false
            try {
                val localApprovalBlockers = if (BackupModuleId.APP_SETTINGS in selectedModules) {
                    readBlockers(appContext)
                } else null

                NexoBackupFileTree.delete(rollback)
                check(rollback.mkdirs()) { "无法创建恢复回滚目录" }
                closeDatabases()

                preparingJournal = true
                val journal = captureRollbackSnapshot(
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
                restoreDatabases(appContext, selectedModules, payloads, manifest.includeNotepad)
                SwitchPhoneRestoreStage.applySelectedResources(appContext, staged, manifest, journal, layout.archive)
                restoreLegacyNotebookTables(appContext, staged, payloads)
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
                    restoreApprovals(appContext, evidence, localApprovalBlockers)
                }
                stageSettingsDataStore(appContext, selectedModules, payloads)
                if (BackupModuleId.CONVERSATIONS_AND_BRANCHES in selectedModules ||
                    BackupModuleId.SKILLS_AND_MCP in selectedModules
                ) {
                    NexoBackupFileTree.delete(File(appContext.noBackupFilesDir, "mcp-continuations"))
                }
                clearWorkManagerDatabases(appContext)

                NexoRestoreLock.writeState(appContext, NexoRestoreLock.STATE_COMMITTED) { commitPublished = true }
                runBlocking { applyPendingSettingsIfReady(appContext, true) }
                runCatching { SwitchPhoneRestoreStage.cleanup(appContext, keepSecrets = true) }
                runCatching { NexoRestoreLock.writeResult(appContext, "完整备份已恢复") }
                logger.info("Switch-phone modular restore applied: modules=${manifest.selectedModules}")
                true
            } catch (failure: Throwable) {
                if (commitPublished) throw failure
                if (preparingJournal) {
                    // Snapshot capture is non-destructive; live filesDir, DBs, and prefs remain untouched.
                    runCatching { SwitchPhoneRestoreStage.cleanup(appContext, keepSecrets = false) }
                        .onFailure(failure::addSuppressed)
                    logger.error(
                        "Switch-phone restore snapshot preparation failed: type=${failure.safeLogType()}\n${failure.safeStackTrace()}",
                    )
                    runCatching { NexoRestoreLock.writeResult(appContext, "恢复准备失败，现有数据已完整保留") }
                    throw failure
                }
                val rolledBack = !mutationStarted || runCatching {
                    rollbackFromJournal(appContext, rollback, journalFile)
                }.onFailure(failure::addSuppressed).isSuccess
                if (rolledBack) SwitchPhoneRestoreStage.cleanup(appContext, keepSecrets = false)
                logger.error("Switch-phone restore failed: type=${failure.safeLogType()}\n${failure.safeStackTrace()}")
                runCatching { NexoRestoreLock.writeResult(appContext, "恢复失败，已尝试回退，请检查数据或使用恢复前快照") }
                throw failure
            }
        }
    }

    private fun captureRollbackSnapshot(
        context: Context,
        rollback: File,
        staged: File,
        selectedModules: Set<BackupModuleId>,
        payloads: Map<BackupModuleId, SwitchPhoneModulePayload>,
        includeNotepad: Boolean,
    ): SwitchPhoneRollbackFiles.RollbackJournal {
        val touchedDbs = buildList {
            if (selectedModules.any { layout.coreTablesInInsertOrder(it, includeNotepad).isNotEmpty() }) {
                add(ProcessOwnership.CORE_DB_NAME)
            }
            if (BackupModuleId.TASKS_AND_AUTOMATION in selectedModules) add(ProcessOwnership.AUTOMATION_DB_NAME)
            if (BackupModuleId.SKILLS_AND_MCP in selectedModules) add(ProcessOwnership.A2A_DB_NAME)
        }
        return SwitchPhoneRollbackFiles.capture(
            context,
            rollback,
            touchedDbs,
            payloads.values.flatMap { it.prefs }.map { it.name }.distinct(),
            (layout.resourceSwapUnits(
                context.filesDir, staged, selectedModules, payloads.mapValues { it.value.resourceRoots },
                payloads[BackupModuleId.APP_SETTINGS]?.browserBookmarks?.initialized == true, includeNotepad,
            ) + legacyNotebookTarget(payloads, staged)?.let { target ->
                val roots = payloads[BackupModuleId.CONVERSATIONS_AND_BRANCHES]?.resourceRoots.orEmpty()
                if (layout.notebookExportRoot in roots) emptyList() else listOf(target)
            }.orEmpty()).distinct(),
            beforeSnapshot(),
        )
    }

    private fun legacyNotebookTarget(
        payloads: Map<BackupModuleId, SwitchPhoneModulePayload>,
        staged: File,
    ): String? {
        val conversations = payloads[BackupModuleId.CONVERSATIONS_AND_BRANCHES] ?: return null
        val tables = conversations.tables.filter { it.table in layout.legacyNotebookTables }
        val manifest = json.decodeFromString<SwitchPhoneBackupManifest>(File(staged, SWITCH_MANIFEST_ENTRY).readText())
        val hasFiles = manifest.entries.any {
            it.path.startsWith(layout.archive.resourceEntryPrefix(BackupModuleId.CONVERSATIONS_AND_BRANCHES) + "independent-notepad/")
        }
        if (tables.isEmpty() && !hasFiles) return null
        return "${layout.notebookExportRoot}/${layout.archive.sha256Hex(File(staged, SWITCH_MANIFEST_ENTRY))}"
    }

    private fun restoreLegacyNotebookTables(
        context: Context,
        staged: File,
        payloads: Map<BackupModuleId, SwitchPhoneModulePayload>,
    ) {
        val tables = payloads[BackupModuleId.CONVERSATIONS_AND_BRANCHES]?.tables.orEmpty()
            .filter { it.table in layout.legacyNotebookTables }
        val relativeTarget = legacyNotebookTarget(payloads, staged) ?: return
        val target = File(context.filesDir, relativeTarget)
        NexoBackupFileTree.requireSafeParents(context.dataDir, target.toPath())
        check(target.mkdirs() || target.isDirectory)
        exportRestoredNotebook(context, target, tables)
    }

    private fun rollbackFromJournal(context: Context, rollback: File, journalFile: File) {
        SwitchPhoneRollbackFiles.rollbackFromJournal(
            context,
            rollback,
            journalFile,
            allowedDatabases = setOf(
                ProcessOwnership.CORE_DB_NAME,
                ProcessOwnership.AUTOMATION_DB_NAME,
                ProcessOwnership.A2A_DB_NAME,
            ),
            archive = layout.archive,
            allowedPreferences = BackupModuleId.entries.flatMapTo(mutableSetOf(), layout::sharedPreferencesNames),
            closeDatabases = closeDatabases,
        )
    }

    private fun clearWorkManagerDatabases(context: Context) {
        listOf(context.noBackupFilesDir, File(context.dataDir, "databases")).forEach { parent ->
            listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
                Files.deleteIfExists(File(parent, "androidx.work.workdb$suffix").toPath())
            }
        }
    }
}
