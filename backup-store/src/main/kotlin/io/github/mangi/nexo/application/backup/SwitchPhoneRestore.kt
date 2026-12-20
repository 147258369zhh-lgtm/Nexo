package io.github.mangi.nexo.application.backup

import android.content.Context
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.repository.NexoBackupCompression
import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.data.repository.NexoBackupFileTree
import io.github.mangi.nexo.data.repository.NexoBackupJsonStreams
import io.github.mangi.nexo.data.repository.NexoBackupSummary
import io.github.mangi.nexo.data.repository.ProviderApiKeyCipher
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
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import io.github.zhh_lgtm.nexo.approval.ApprovalPreferenceBackup
import io.github.mangi.nexo.core.AgentLogger

/**
 * Inspects, stages, and transactionally applies switch-phone modular backups under [NexoRestoreLock].
 */
abstract class SwitchPhoneRestore<Stores : Any>(
    layout: SwitchPhoneLayout,
    private val payloads: SwitchPhonePayloadVerifier,
    settings: SwitchPhoneSettings,
    currentVersions: () -> Map<String, Int>,
    private val scanner: () -> SwitchPhonePreflight,
    private val exporter: () -> SwitchPhoneExport<Stores>,
    private val defaultStores: (Context, ProviderApiKeyCipher) -> Stores,
    private val cipherOf: (Stores) -> ProviderApiKeyCipher,
    applySecrets: suspend (Context, PortableSecretsBundle, Stores) -> Unit,
    private val logger: AgentLogger,
    closeDatabases: () -> Unit,
    beforeSnapshot: () -> ((String) -> Unit)?,
    readBlockers: (Context) -> ApprovalPreferenceBackup,
    restoreApprovals: (Context, ApprovalPreferenceBackup?, ApprovalPreferenceBackup?) -> Unit,
    restoreDatabases: (Context, Set<BackupModuleId>, Map<BackupModuleId, SwitchPhoneModulePayload>, Boolean) -> Unit,
    exportRestoredNotebook: (Context, File, List<LogicalTableSnapshot>) -> Unit,
) {
    private val verifier = SwitchPhoneBackupVerifier(
        layout.archive, NexoBackupJsonStreams.json, currentVersions, payloads::verifySecrets,
    )
    private val deferred = SwitchPhoneDeferredRestore(settings, logger, applySecrets)
    private val transaction = SwitchPhoneRestoreTransaction(
        layout, verifier, payloads, logger, closeDatabases, beforeSnapshot, readBlockers, restoreApprovals,
        restoreDatabases, exportRestoredNotebook, deferred::stageSettingsDataStore, deferred::applyPendingSettingsIfReady,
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
            payloads.readVerified(appContext.filesDir, temp, manifest)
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
        secretStores: Stores = defaultStores(context, providerKeyCipher),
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
                        stageEncryptedSecrets(
                            secretBytes,
                            incomingSecrets,
                            cipherOf(secretStores),
                            secretsWrapper,
                        )
                    }
                    verified
                } finally {
                    secretBytes?.fill(0)
                }
                onPhase("validate_logical_data")
                payloads.readVerified(appContext.filesDir, staged, manifest)

                onPhase("safety_snapshot")
                val safetyTarget = File(NexoRestoreLock.controlDir(appContext), "pre-restore.nexo-backup")
                Files.deleteIfExists(safetyTemp.toPath())
                try {
                    outerContext.ensureActive()
                    val modulesToSnapshot = manifest.resolvedModules()
                    val effectiveModules = if (safetyPassword != null) modulesToSnapshot else {
                        modulesToSnapshot.filterNot {
                            scanner().requiresPasswordForSelection(appContext, setOf(it))
                        }.toSet()
                    }
                    if (effectiveModules.isNotEmpty()) {
                        safetyTemp.outputStream().buffered().use { out ->
                            exporter().export(
                                context = appContext,
                                output = out,
                                selectedModules = effectiveModules,
                                password = safetyPassword,
                                includeNotepad = manifest.includeNotepad,
                                compression = NexoBackupCompression.FAST,
                                providerKeyCipher = cipherOf(secretStores),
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
                    logger.warn("Pre-restore export unavailable: type=" + failure.safeLogType())
                }
                manifest
            }.let { verifier.summaryFromManifest(it, restartRequired = true) }
        }
    }

    /** Called from Application.onCreate before Room/DataStore consumers start. */
    fun applyPendingRestore(context: Context): Boolean = transaction.applyPendingRestore(context)

    /**
     * Idempotent startup completion step that finishes deferred SettingsDataStore apply and
     * re-encrypts Keystore-wrapped staged secrets under [NexoRestoreLock]. Safe to await
     * sequentially from Application.onCreate() or call repeatedly; surfaces failures cleanly.
     */
    suspend fun restorePortableSecretsAfterStartup(
        context: Context,
        providerKeyCipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context),
        secretsWrapper: RestoreSecretsKeystoreWrapper = RestoreSecretsKeystoreWrapper.default(),
        secretStores: Stores = defaultStores(context, providerKeyCipher),
    ) = deferred.complete(context, secretsWrapper, secretStores)

    private fun stageEncryptedSecrets(
        rawSecretBytes: ByteArray,
        destination: File,
        providerKeyCipher: ProviderApiKeyCipher,
        secretsWrapper: RestoreSecretsKeystoreWrapper,
    ) {
        val json = NexoBackupJsonStreams.json
        val decoded = json.decodeFromString<PortableSecretsBundle>(rawSecretBytes.toString(Charsets.UTF_8))
        val rewrapped = if (decoded.providerApiKeys.isEmpty()) decoded else {
            decoded.copy(
                providerApiKeys = emptyMap(),
                restoredProviderApiKeyCiphertexts = decoded.providerApiKeys.mapValues { (id, plain) ->
                    providerKeyCipher.encrypt(id, plain)
                },
            )
        }
        val encoded = json.encodeToString(rewrapped).toByteArray(Charsets.UTF_8)
        try {
            secretsWrapper.wrapToFile(encoded, destination)
        } finally {
            encoded.fill(0)
        }
    }
}
