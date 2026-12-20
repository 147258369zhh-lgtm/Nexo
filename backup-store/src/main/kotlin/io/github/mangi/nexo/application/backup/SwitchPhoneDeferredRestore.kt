package io.github.mangi.nexo.application.backup

import android.content.Context
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.core.safeStackTrace
import io.github.mangi.nexo.data.repository.NexoBackupJsonStreams
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import io.github.mangi.nexo.core.AgentLogger

/** Deferred settings and secrets are only eligible after the committed restore has been cleaned up. */
internal class SwitchPhoneDeferredRestore<Stores : Any>(
    private val settings: SwitchPhoneSettings,
    private val logger: AgentLogger,
    private val applySecrets: suspend (Context, PortableSecretsBundle, Stores) -> Unit,
) {
    private val json = NexoBackupJsonStreams.json

    suspend fun complete(
        context: Context,
        secretsWrapper: RestoreSecretsKeystoreWrapper,
        secretStores: Stores,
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
                logger.error(
                    "Switch-phone deferred settings restore failed: type=${failure.safeLogType()}\n${failure.safeStackTrace()}",
                )
            }
            if (secretsFile.isFile) {
                try {
                    applyStagedSecretsBundle(appContext, secretsFile, secretsWrapper, secretStores)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    secretsFailure = failure
                    logger.error(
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

    private suspend fun applyStagedSecretsBundle(
        context: Context,
        secretsFile: File,
        secretsWrapper: RestoreSecretsKeystoreWrapper,
        secretStores: Stores,
    ) {
        val rawBytes = secretsWrapper.unwrapFromFile(secretsFile)
        val bundle = try {
            json.decodeFromString<PortableSecretsBundle>(rawBytes.toString(Charsets.UTF_8))
        } finally {
            rawBytes.fill(0)
        }
        applySecrets(context, bundle, secretStores)
        if (secretsFile.exists() && !secretsFile.delete()) {
            throw IOException("迁移凭据已恢复，但临时加密文件清理失败")
        }
        logger.info("Switch-phone portable credentials re-encrypted to destination Keystore")
    }

    fun stageSettingsDataStore(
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

    suspend fun applyPendingSettingsIfReady(context: Context, bestEffort: Boolean) {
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
            pending.modelSettings?.let { settings.applyModelSettings(it) }
            pending.appSettings?.let { settings.applyAppSettings(it) }
            NexoRestoreLock.deleteControl(pendingFile)
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            if (bestEffort) return
            throw IOException("无法写入待恢复的应用设置", failure)
        }
    }
}
