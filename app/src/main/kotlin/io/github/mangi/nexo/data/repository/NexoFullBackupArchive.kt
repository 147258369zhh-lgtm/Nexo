package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.application.backup.BackupSecretStores
import io.github.mangi.nexo.application.backup.NexoRestoreLock
import io.github.mangi.nexo.application.backup.PortableSecretsBundle
import io.github.mangi.nexo.application.backup.RestoreSecretsKeystoreWrapper
import io.github.mangi.nexo.application.backup.SWITCH_BACKUP_FORMAT
import io.github.mangi.nexo.application.backup.SWITCH_BACKUP_SCHEMA_VERSION
import io.github.mangi.nexo.application.backup.SwitchPhoneBackupExporter
import io.github.mangi.nexo.application.backup.SwitchPhoneBackupRestorer
import io.github.mangi.nexo.application.backup.SwitchPhoneBackupScanner
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.BackupScanReport
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Facade preserving startup and UI backup entrypoints while delegating all archive export,
 * inspection, staging, startup apply, and credential re-encryption to the Nexo 2.0
 * switch-phone modular engine under `application.backup`.
 */
internal object NexoFullBackupArchive {
    const val FORMAT: String = SWITCH_BACKUP_FORMAT
    const val SCHEMA_VERSION: Int = SWITCH_BACKUP_SCHEMA_VERSION

    suspend fun scan(
        context: Context,
        includeNotepad: Boolean = true,
    ): BackupScanReport = SwitchPhoneBackupScanner.scan(context, includeNotepad = includeNotepad)

    suspend fun requiresEncryption(
        context: Context,
        selectedModules: Set<BackupModuleId> = BackupModuleId.ALL,
    ): Boolean = SwitchPhoneBackupScanner.requiresPasswordForSelection(context, selectedModules)

    /** Export a switch-phone modular archive. A non-empty password streams AES-256-GCM framing. */
    suspend fun export(
        context: Context,
        output: OutputStream,
        password: String? = null,
        onPhase: (String) -> Unit = {},
        onProgress: (NexoBackupProgress) -> Unit = {},
        selectedModules: Set<BackupModuleId>? = null,
        includeAppFiles: Boolean = true,
        includeNotepad: Boolean = true,
        compression: NexoBackupCompression = NexoBackupCompression.COMPACT,
        providerKeyCipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context),
        secretStores: BackupSecretStores = BackupSecretStores.default(context, providerKeyCipher),
    ): NexoBackupSummary {
        val effectiveModules = selectedModules ?: if (includeAppFiles) {
            BackupModuleId.ALL
        } else {
            BackupModuleId.ALL - BackupModuleId.WORKSPACE_FILES
        }
        return SwitchPhoneBackupExporter.export(
            context = context,
            output = output,
            selectedModules = effectiveModules,
            password = password,
            includeNotepad = includeNotepad,
            compression = compression,
            onPhase = onPhase,
            onProgress = onProgress,
            providerKeyCipher = secretStores.providerKeyCipher,
            secretStores = secretStores,
        )
    }

    /** Re-encrypt Keystore-wrapped staged secrets and finalize deferred SettingsDataStore apply. */
    suspend fun restorePortableSecretsAfterStartup(
        context: Context,
        providerKeyCipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context),
        secretsWrapper: RestoreSecretsKeystoreWrapper = RestoreSecretsKeystoreWrapper.default(),
        secretStores: BackupSecretStores = BackupSecretStores.default(context, providerKeyCipher),
    ) = SwitchPhoneBackupRestorer.restorePortableSecretsAfterStartup(
        context = context,
        providerKeyCipher = secretStores.providerKeyCipher,
        secretsWrapper = secretsWrapper,
        secretStores = secretStores,
    )

    /**
     * Import either a legacy portable JSON backup or a Nexo 2.0 switch-phone archive.
     * Switch-phone archives are verified and staged under [NexoRestoreLock] for startup apply.
     */
    suspend fun import(
        context: Context,
        input: InputStream,
        password: String? = null,
        onCommitted: () -> Unit = {},
        forgetCredentials: (String) -> Unit = ProviderCredentialRepository::forget,
        onPhase: (String) -> Unit = {},
        providerKeyCipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context),
        secretsWrapper: RestoreSecretsKeystoreWrapper = RestoreSecretsKeystoreWrapper.default(),
        secretStores: BackupSecretStores = BackupSecretStores.default(context, providerKeyCipher),
    ): NexoBackupSummary = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        BackupInput.read(input, password,
            eta = { EtaBackupMigration.import(appContext, it, password, onCommitted, forgetCredentials, onPhase, providerKeyCipher) },
            logical = { NexoBackupRepository.import(appContext, it, onCommitted, forgetCredentials, onPhase, providerKeyCipher) },
            archive = { stream, encrypted ->
                SwitchPhoneBackupRestorer.stage(
                    context = appContext,
                    input = stream,
                    encrypted = encrypted,
                    safetyPassword = password?.takeIf(String::isNotEmpty),
                    onPhase = onPhase,
                    providerKeyCipher = secretStores.providerKeyCipher,
                    secretsWrapper = secretsWrapper,
                    secretStores = secretStores,
                )
            },
        )
    }

    suspend fun inspect(
        context: Context,
        input: InputStream,
        password: String? = null,
        onPhase: (String) -> Unit = {},
    ): NexoBackupSummary = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        onPhase("verify_file")
        BackupInput.read(input, password,
            eta = { EtaBackupMigration.inspect(appContext, it, password).also { onPhase("inspect_complete") } },
            logical = { NexoBackupRepository.inspect(appContext, it).also { onPhase("inspect_complete") } },
            archive = { stream, encrypted -> SwitchPhoneBackupRestorer.inspect(appContext, stream, encrypted, onPhase) },
        )
    }

    fun hasPendingRestore(context: Context): Boolean = NexoRestoreLock.hasPendingRestore(context)

    fun restoreResult(context: Context): String? = NexoRestoreLock.readResult(context)

    /** Must be called from Application.onCreate before any Room/DataStore consumer is initialized. */
    fun applyPendingRestore(context: Context): Boolean =
        SwitchPhoneBackupRestorer.applyPendingRestore(context)
}

internal typealias NexoPortableSecrets = PortableSecretsBundle
