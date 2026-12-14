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
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Facade preserving startup and UI backup entrypoints while delegating all archive export,
 * inspection, staging, startup apply, and credential re-encryption to the Nexo 2.0
 * switch-phone modular engine under `application.backup`.
 */
internal object NexoFullBackupArchive {
    const val SUFFIX: String = ".nexo-backup"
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
        val probe = PushbackInputStream(BufferedInputStream(input), 4096)
        val prefix = readPrefix(probe, 64)
        probe.unread(prefix)
        when {
            isRetiredBackupContainer(prefix) -> EtaBackupMigration.import(
                context = appContext,
                input = probe,
                password = password,
                onCommitted = onCommitted,
                forgetCredentials = forgetCredentials,
                onPhase = onPhase,
            )
            isJson(prefix) -> {
                val header = readPrefix(probe, 2048)
                probe.unread(header)
                if (isEtaJson(header)) EtaBackupMigration.import(
                    context = appContext,
                    input = probe,
                    password = password,
                    onCommitted = onCommitted,
                    forgetCredentials = forgetCredentials,
                    onPhase = onPhase,
                ) else NexoBackupRepository.import(
                    context = appContext,
                    input = probe,
                    onCommitted = onCommitted,
                    forgetCredentials = forgetCredentials,
                    onPhase = onPhase,
                    providerKeyCipher = providerKeyCipher,
                )
            }
            NexoBackupEncryptedInputStream.hasMagic(prefix) -> {
                val secret = password?.takeIf(String::isNotEmpty)
                    ?: throw NexoBackupException("此备份已加密，请输入备份密码")
                NexoBackupEncryptedInputStream(probe, secret).use { decrypted ->
                    val decoded = PushbackInputStream(BufferedInputStream(decrypted), 64)
                    val header = readPrefix(decoded, 64)
                    decoded.unread(header)
                    if (isJson(header)) {
                        NexoBackupRepository.import(
                            context = appContext,
                            input = decoded,
                            onCommitted = onCommitted,
                            forgetCredentials = forgetCredentials,
                            onPhase = onPhase,
                            providerKeyCipher = providerKeyCipher,
                        ).copy(encrypted = true)
                    } else {
                        SwitchPhoneBackupRestorer.stage(
                            context = appContext,
                            input = decoded,
                            encrypted = true,
                            safetyPassword = secret,
                            onPhase = onPhase,
                            providerKeyCipher = secretStores.providerKeyCipher,
                            secretsWrapper = secretsWrapper,
                            secretStores = secretStores,
                        )
                    }
                }
            }
            isZip(prefix) -> SwitchPhoneBackupRestorer.stage(
                context = appContext,
                input = probe,
                encrypted = false,
                safetyPassword = password?.takeIf(String::isNotEmpty),
                onPhase = onPhase,
                providerKeyCipher = secretStores.providerKeyCipher,
                secretsWrapper = secretsWrapper,
                secretStores = secretStores,
            )
            else -> throw NexoBackupException("无法识别备份格式")
        }
    }

    suspend fun inspect(
        context: Context,
        input: InputStream,
        password: String? = null,
        onPhase: (String) -> Unit = {},
    ): NexoBackupSummary = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        onPhase("verify_file")
        val probe = PushbackInputStream(BufferedInputStream(input), 4096)
        val prefix = readPrefix(probe, 64)
        probe.unread(prefix)
        when {
            isRetiredBackupContainer(prefix) -> EtaBackupMigration.inspect(appContext, probe, password).also {
                onPhase("inspect_complete")
            }
            isJson(prefix) -> {
                val header = readPrefix(probe, 2048)
                probe.unread(header)
                if (isEtaJson(header)) {
                    EtaBackupMigration.inspect(appContext, probe, password).also {
                        onPhase("inspect_complete")
                    }
                } else {
                    NexoBackupRepository.inspect(appContext, probe).also {
                        onPhase("inspect_complete")
                    }
                }
            }
            NexoBackupEncryptedInputStream.hasMagic(prefix) -> {
                val secret = password?.takeIf(String::isNotEmpty)
                    ?: throw NexoBackupException("此备份已加密，请输入备份密码")
                NexoBackupEncryptedInputStream(probe, secret).use { decrypted ->
                    val decoded = PushbackInputStream(BufferedInputStream(decrypted), 64)
                    val header = readPrefix(decoded, 64)
                    decoded.unread(header)
                    if (isJson(header)) {
                        NexoBackupRepository.inspect(appContext, decoded).copy(encrypted = true).also {
                            onPhase("inspect_complete")
                        }
                    } else {
                        SwitchPhoneBackupRestorer.inspect(
                            context = appContext,
                            input = decoded,
                            encrypted = true,
                            onPhase = onPhase,
                        )
                    }
                }
            }
            isZip(prefix) -> SwitchPhoneBackupRestorer.inspect(
                context = appContext,
                input = probe,
                encrypted = false,
                onPhase = onPhase,
            )
            else -> throw NexoBackupException("无法识别备份格式")
        }
    }

    fun hasPendingRestore(context: Context): Boolean = NexoRestoreLock.hasPendingRestore(context)

    fun restoreResult(context: Context): String? = NexoRestoreLock.readResult(context)

    /** Must be called from Application.onCreate before any Room/DataStore consumer is initialized. */
    fun applyPendingRestore(context: Context): Boolean =
        SwitchPhoneBackupRestorer.applyPendingRestore(context)

    private fun readPrefix(input: InputStream, limit: Int): ByteArray {
        val bytes = ByteArray(limit)
        var count = 0
        while (count < limit) {
            val read = input.read(bytes, count, limit - count)
            if (read < 0) break
            count += read
        }
        return bytes.copyOf(count)
    }

    private fun isJson(prefix: ByteArray): Boolean = prefix
        .dropWhile { it == ' '.code.toByte() || it == '\n'.code.toByte() || it == '\r'.code.toByte() || it == '\t'.code.toByte() }
        .firstOrNull() == '{'.code.toByte()

    private fun isEtaJson(prefix: ByteArray): Boolean = String(prefix, Charsets.UTF_8)
        .contains("\"format\"\\s*:\\s*\"eta-backup\"".toRegex())
    private fun isZip(prefix: ByteArray): Boolean = prefix.size >= 4 &&
        prefix[0] == 'P'.code.toByte() && prefix[1] == 'K'.code.toByte()
}

internal typealias NexoPortableSecrets = PortableSecretsBundle
