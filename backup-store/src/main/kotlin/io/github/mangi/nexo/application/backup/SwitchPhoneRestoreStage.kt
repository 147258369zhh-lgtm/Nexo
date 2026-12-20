package io.github.mangi.nexo.application.backup

import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.data.repository.NexoBackupFileTree
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Caller holds NexoRestoreLock across validation, snapshot, and publication. */
object SwitchPhoneRestoreStage {
    suspend fun publish(
        appContext: Context,
        onPhase: (String) -> Unit,
        prepare: suspend (staged: File, incomingSecrets: File, safetyTemp: File) -> SwitchPhoneBackupManifest,
    ): SwitchPhoneBackupManifest {
        val outerContext = currentCoroutineContext()
        check(NexoRestoreLock.readState(appContext) == null)
        val control = NexoRestoreLock.controlDir(appContext).apply { mkdirs() }
        val staged = NexoRestoreLock.stagedDir(appContext)
        val stagedSecrets = NexoRestoreLock.stagedSecretsFile(appContext)
        val incomingSecrets = File(control, "incoming-secrets.enc")
        val previous = PreviousRestoreRetry(appContext)
        previous.recoverIfInterrupted()
        val safetyTemp = File(control, "pre-restore.tmp")
        var publishing = false
        try {
            NexoBackupFileTree.delete(staged)
            previous.capture()
            Files.deleteIfExists(incomingSecrets.toPath())
            if (!staged.mkdirs()) throw IOException("无法创建恢复暂存目录")
            val manifest = prepare(staged, incomingSecrets, safetyTemp)
            Files.deleteIfExists(safetyTemp.toPath())
            onPhase("stage_restore")
            outerContext.ensureActive()
            // Previous deferred files stay recoverable until the restore commits.

            if (manifest.entries.any { it.path == SWITCH_SECRETS_ENTRY }) {
                NexoBackupFileTree.moveReplacing(incomingSecrets, stagedSecrets)
            } else {
                Files.deleteIfExists(stagedSecrets.toPath())
            }
            NexoRestoreLock.deleteControl(NexoRestoreLock.pendingSettingsFile(appContext))
            outerContext.ensureActive()
            NexoRestoreLock.writeState(appContext, NexoRestoreLock.STATE_PENDING) { publishing = true }
            NexoRestoreLock.clearResult(appContext)
            AndroidAgentLogger.info(
                "Switch-phone backup staged: modules=${manifest.selectedModules.size} entries=${manifest.entries.size}",
            )
            return manifest
        } catch (failure: Throwable) {
            val primary = when (failure) {
                is CancellationException, is Error, is NexoBackupException -> failure
                else -> NexoBackupException("换机备份导入失败，现有数据未替换", failure)
            }
            fun clean(action: () -> Unit) {
                try { action() } catch (error: Exception) { primary.addSuppressed(error) }
            }
            if (!publishing) {
                clean { Files.deleteIfExists(incomingSecrets.toPath()) }
                clean {
                    previous.recoverIfInterrupted()
                    NexoBackupFileTree.delete(staged)
                }
            }
            clean { Files.deleteIfExists(safetyTemp.toPath()) }
            throw primary
        }
    }

    fun recoverUnpublished(context: Context) {
        if (PreviousRestoreRetry(context).recoverIfInterrupted()) {
            NexoBackupFileTree.delete(NexoRestoreLock.stagedDir(context))
            val control = NexoRestoreLock.controlDir(context)
            Files.deleteIfExists(File(control, "incoming-secrets.enc").toPath())
            Files.deleteIfExists(File(control, "pre-restore.tmp").toPath())
        }
    }

    fun applySelectedResources(
        context: Context,
        staged: File,
        manifest: SwitchPhoneBackupManifest,
        journal: SwitchPhoneRollbackFiles.RollbackJournal,
        archive: SwitchPhoneArchive,
    ) {
        val filesDir = context.filesDir
        manifest.resolvedModules().forEach { module ->
            val prefix = archive.resourceEntryPrefix(module)
            manifest.entries.filter { it.moduleId == module.wireId && it.path.startsWith(prefix) }.forEach { entry ->
                val rel = archive.normalizeArchiveEntry(entry.path.removePrefix(prefix))
                val destination = if (module == BackupModuleId.CONVERSATIONS_AND_BRANCHES &&
                    rel.startsWith("independent-notepad/")
                ) {
                    val hash = archive.sha256Hex(File(staged, SWITCH_MANIFEST_ENTRY))
                    File(filesDir, "workspace/notebook-export/$hash/legacy-files/${rel.removePrefix("independent-notepad/")}")
                } else if (module == BackupModuleId.WORKSPACE_FILES &&
                    (rel == "workspace" || rel.startsWith("workspace/"))
                ) {
                    // The original root has already been cleared. Re-probing could switch locations.
                    val original = journal.resourceUnits.single {
                        it == "terminal/workspace" || it == "terminal-user/workspace" || it == "workspace"
                    }
                    File(File(filesDir, original), rel.removePrefix("workspace").trimStart('/'))
                } else {
                    File(filesDir, rel)
                }
                NexoBackupFileTree.requireSafeParents(context.dataDir, destination.toPath())
                destination.parentFile?.mkdirs()
                NexoBackupFileTree.moveReplacing(File(staged, entry.path), destination)
                NexoBackupFileTree.setMode(destination.toPath(), entry.mode)
            }
        }
    }

    fun cleanup(context: Context, keepSecrets: Boolean) {
        val control = NexoRestoreLock.controlDir(context)
        if (!keepSecrets) {
            Files.deleteIfExists(NexoRestoreLock.stagedSecretsFile(context).toPath())
            NexoRestoreLock.deleteControl(NexoRestoreLock.pendingSettingsFile(context))
        }
        val previous = PreviousRestoreRetry(context)
        if (keepSecrets) previous.discard()
        NexoBackupFileTree.delete(NexoRestoreLock.stagedDir(context))
        // After rollback, keep all DB snapshots until the state machine has left STATE_APPLYING.
        if (!keepSecrets) NexoRestoreLock.deleteState(context)
        NexoRestoreLock.deleteControl(File(control, SwitchPhoneRollbackFiles.ROLLBACK_JOURNAL_NAME))
        NexoBackupFileTree.delete(NexoRestoreLock.rollbackDir(context))
        if (keepSecrets) NexoRestoreLock.deleteState(context) else previous.recoverIfInterrupted()
    }
}

/** A validated new import must not destroy the previous committed retry if it later rolls back. */
private class PreviousRestoreRetry(context: Context) {
    private val dir = File(NexoRestoreLock.controlDir(context), "previous-retry")
    private val ready = File(dir, "ready")
    private val previousSecrets = File(dir, "secrets.enc")
    private val previousSettings = File(dir, "settings")
    private val secrets = NexoRestoreLock.stagedSecretsFile(context)
    private val settings = NexoRestoreLock.pendingSettingsFile(context)

    fun capture() {
        discard()
        check(dir.mkdirs())
        if (secrets.isFile) copyAndSync(secrets, previousSecrets)
        NexoRestoreLock.readControl(settings)?.let { NexoRestoreLock.writeControl(previousSettings, it) }
        NexoRestoreLock.writeControl(ready, "ready")
    }

    fun recoverIfInterrupted(): Boolean {
        if (NexoRestoreLock.readControl(ready) == null) return false
        if (previousSecrets.isFile) copyAndSync(previousSecrets, secrets)
        else Files.deleteIfExists(secrets.toPath())
        val raw = NexoRestoreLock.readControl(previousSettings)
        if (raw == null) NexoRestoreLock.deleteControl(settings)
        else NexoRestoreLock.writeControl(settings, raw)
        discard()
        return true
    }

    private fun copyAndSync(source: File, target: File) {
        source.inputStream().use { input ->
            target.outputStream().use { output ->
                input.copyTo(output)
                output.fd.sync()
            }
        }
    }

    fun discard() {
        if (!dir.exists()) return
        NexoRestoreLock.deleteControl(ready)
        NexoBackupFileTree.delete(dir)
    }
}
