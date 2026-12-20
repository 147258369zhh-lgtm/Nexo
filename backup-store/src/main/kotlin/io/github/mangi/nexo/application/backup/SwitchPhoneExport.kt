package io.github.mangi.nexo.application.backup

import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.core.safeStackTrace
import io.github.mangi.nexo.data.repository.ConversationAttachmentDrafts
import io.github.mangi.nexo.data.repository.ConversationDraftRepository
import io.github.mangi.nexo.data.repository.NexoBackupCompression
import io.github.mangi.nexo.data.repository.NexoBackupEncryptedOutputStream
import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.data.repository.NexoBackupJsonStreams
import io.github.mangi.nexo.data.repository.NexoBackupMigration
import io.github.mangi.nexo.data.repository.NexoBackupProgress
import io.github.mangi.nexo.data.repository.NexoBackupSummary
import io.github.mangi.nexo.data.repository.ProviderApiKeyCipher
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.NexoProduct
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

/**
 * Transactional logical switch-phone backup exporter.
 *
 * Guarantees:
 * - Zero raw `.db` / `-wal` / `-shm` / `-journal` files in the archive.
 * - Zero Linux rootfs files and zero local LLM weight binaries (config manifests only).
 * - Mandatory AES-256-GCM streaming encryption when any selected module carries live secrets.
 * - Zero plaintext temp secret files on disk; secret byte buffers are zeroed in `finally`.
 */
abstract class SwitchPhoneExport<Stores : Any>(
    private val layout: SwitchPhoneLayout,
    private val settings: SwitchPhoneSettings,
    private val scanner: SwitchPhonePreflight,
    private val snapshots: SwitchPhoneSnapshots<*, *>,
    private val versionName: String,
    private val databaseVersions: () -> Map<String, Int>,
    private val defaultStores: (Context, ProviderApiKeyCipher) -> Stores,
    private val captureSecrets: suspend (Context, Set<BackupModuleId>, Stores) -> PortableSecretsBundle,
) {
    private val writer = SwitchPhoneArchiveWriter(layout)
    private companion object {
        private const val MAX_ARCHIVE_BYTES = SwitchPhoneBackupVerifier.MAX_ARCHIVE_BYTES
        private const val MAX_MANIFEST_BYTES = SwitchPhoneBackupVerifier.MAX_MANIFEST_BYTES
        private const val MAX_SECRETS_BYTES = SwitchPhoneBackupVerifier.MAX_SECRETS_BYTES
        private const val STREAM_BUFFER_BYTES = 256 * 1024
    }

    private val json = NexoBackupJsonStreams.json

    suspend fun export(
        context: Context,
        output: OutputStream,
        selectedModules: Set<BackupModuleId> = BackupModuleId.ALL,
        password: String? = null,
        includeNotepad: Boolean = true,
        compression: NexoBackupCompression = NexoBackupCompression.COMPACT,
        onPhase: (String) -> Unit = {},
        onProgress: (NexoBackupProgress) -> Unit = {},
        providerKeyCipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context),
        secretStores: Stores = defaultStores(context, providerKeyCipher),
    ): NexoBackupSummary = withContext(Dispatchers.IO) {
        if (selectedModules.isEmpty()) throw NexoBackupException("请至少选择一个备份模块")
        val appContext = context.applicationContext
        val orderedModules = BackupModuleId.entries.filter { it in selectedModules }
        val secret = password?.takeIf(String::isNotEmpty)
        var phase = "prepare_export"
        var writtenFiles = 0
        var writtenRecords = 0L
        var writtenBytes = 0L
        var lastProgressNs = 0L

        fun reportProgress(force: Boolean = false) {
            val now = System.nanoTime()
            if (force || now - lastProgressNs >= 200_000_000L) {
                onProgress(NexoBackupProgress(phase, writtenFiles, writtenRecords, writtenBytes))
                lastProgressNs = now
            }
        }

        try {
            onPhase(phase); reportProgress(force = true)
            if (BackupModuleId.CONVERSATIONS_AND_BRANCHES in selectedModules || BackupModuleId.TASKS_AND_AUTOMATION in selectedModules) {
                ConversationDraftRepository.get(appContext).flush()
                ConversationAttachmentDrafts.get(appContext).flush()
            }
            if (secret == null && scanner.requiresPasswordForSelection(appContext, selectedModules)) {
                throw NexoBackupException("所选模块包含 API 密钥或登录凭据，请设置备份密码")
            }
            val portableSecrets = captureSecrets(appContext, selectedModules, secretStores)
            val hasSecrets = portableSecrets.hasCredentials() ||
                (BackupModuleId.MODELS_AND_CREDENTIALS in selectedModules && settings.hasCachedRuntimeApiKey(appContext))
            if (secret == null && hasSecrets) throw NexoBackupException("所选模块包含 API 密钥或登录凭据，请设置备份密码")
            val scanSnapshot = scanner.scan(appContext, includeNotepad = includeNotepad)
            phase = "logical_snapshot"; onPhase(phase); reportProgress(force = true)
            val captured = snapshots.captureModulePayloads(appContext, orderedModules, includeNotepad)

            val sink = if (secret == null) output else NexoBackupEncryptedOutputStream(output, secret)
            val borrowed = object : OutputStream() {
                override fun write(value: Int) = sink.write(value)
                override fun write(buffer: ByteArray, offset: Int, length: Int) = sink.write(buffer, offset, length)
                override fun flush() = sink.flush()
                override fun close() = flush()
            }

            val entries = mutableListOf<SwitchPhoneEntryManifest>()
            val perModuleCounts = linkedMapOf<BackupModuleId, Int>()
            val perModuleBytes = linkedMapOf<BackupModuleId, Long>()
            val perModuleSecretFlags = linkedMapOf<BackupModuleId, Boolean>()

            ZipOutputStream(borrowed.buffered(STREAM_BUFFER_BYTES), Charsets.UTF_8).use { zip ->
                zip.setLevel(
                    if (compression == NexoBackupCompression.FAST) Deflater.NO_COMPRESSION
                    else Deflater.BEST_SPEED,
                )

                for (module in orderedModules) {
                    currentCoroutineContext().ensureActive()
                    val payload = captured.payloads.getValue(module)
                    val payloadEntry = writer.writeBytesEntry(
                        zip, layout.archive.modulePayloadEntry(module), module,
                        json.encodeToString(payload).toByteArray(Charsets.UTF_8), secret != null,
                    )
                    entries += payloadEntry
                    writtenFiles++
                    writtenBytes += payloadEntry.size
                    writtenRecords += (payload.browserBookmarks?.items?.size ?: 0) +
                        payload.tables.sumOf { it.rows.size.toLong() } +
                        payload.miniAppDatabases.sumOf { db -> db.tables.sumOf { it.rows.size.toLong() } }
                    reportProgress()
                    phase = "private_data"; onPhase(phase)
                    val resourceFilesCount = writer.writeModuleResources(
                        zip, appContext.filesDir, module, includeNotepad, secret != null, entries,
                        { writtenBytes },
                        { delta -> writtenBytes += delta; reportProgress() },
                        { writtenFiles++; reportProgress() },
                    )
                    val moduleEntries = entries.filter { it.moduleId == module.wireId }
                    perModuleBytes[module] = moduleEntries.sumOf { it.size }
                    perModuleCounts[module] = (scanSnapshot.module(module)?.itemCount ?: 0).coerceAtLeast(resourceFilesCount)
                    perModuleSecretFlags[module] = moduleHasSecrets(module, portableSecrets, appContext)
                }

                if (portableSecrets.hasCredentials()) {
                    check(secret != null) { "Plaintext export must never write portable secrets" }
                    phase = "portable_secrets"; onPhase(phase); reportProgress(force = true)
                    val secretBytes = json.encodeToString(portableSecrets).toByteArray(Charsets.UTF_8)
                    try {
                        if (secretBytes.size > MAX_SECRETS_BYTES) throw NexoBackupException("迁移凭据条目超过大小限制")
                        val secretEntry = writer.writeBytesEntry(
                            zip, SWITCH_SECRETS_ENTRY, BackupModuleId.MODELS_AND_CREDENTIALS, secretBytes, true, "secrets",
                        )
                        entries += secretEntry; writtenFiles++; writtenBytes += secretEntry.size
                    } finally {
                        secretBytes.fill(0)
                    }
                }

                phase = "manifest"; onPhase(phase); reportProgress(force = true)
                val moduleSummaries = orderedModules.map { module ->
                    val members = entries.filter { it.moduleId == module.wireId }
                    SwitchPhoneModuleManifest(
                        moduleId = module.wireId,
                        itemCount = perModuleCounts[module] ?: 0,
                        bytes = members.sumOf { it.size },
                        entryCount = members.size,
                        hasSecrets = perModuleSecretFlags[module] == true,
                        sha256 = layout.archive.moduleSha256(members),
                    )
                }
                val manifest = SwitchPhoneBackupManifest(
                    exportedAt = System.currentTimeMillis(),
                    appVersion = versionName,
                    sourceApplicationId = NexoProduct.APPLICATION_ID,
                    migrationSchemaVersion = NexoProduct.DATA_SCHEMA_VERSION,
                    encrypted = secret != null,
                    selectedModules = orderedModules.map { it.wireId },
                    includeNotepad = includeNotepad,
                    excludedLinuxBytes = scanSnapshot.excludedLinuxBytes,
                    excludedLocalModelBytes = scanSnapshot.excludedLocalModelBytes,
                    databaseVersions = databaseVersions(),
                    moduleSummaries = moduleSummaries,
                    entries = entries,
                    totalEntries = entries.size,
                    totalBytes = entries.sumOf { it.size },
                    providerCount = captured.providerCount,
                    modelCount = captured.modelCount,
                    conversationCount = captured.conversationCount,
                    messageCount = captured.messageCount,
                    memoryBytes = captured.memoryBytes,
                    characterCount = captured.characterCount,
                )
                currentCoroutineContext().ensureActive()
                if (manifest.entries.size >= SwitchPhoneBackupVerifier.MAX_ENTRIES) {
                    throw NexoBackupException("备份条目超过上限，请清理后重试")
                }
                NexoBackupMigration.validateSwitchManifest(manifest)
                val manifestBytes = json.encodeToString(manifest).toByteArray(Charsets.UTF_8)
                if (manifestBytes.size > MAX_MANIFEST_BYTES) {
                    throw NexoBackupException("备份清单超过大小限制")
                }
                if (manifest.totalBytes > MAX_ARCHIVE_BYTES - manifestBytes.size) {
                    throw NexoBackupException("备份内容超过 8 GiB 限制")
                }
                zip.putNextEntry(ZipEntry(SWITCH_MANIFEST_ENTRY))
                zip.write(manifestBytes)
                zip.closeEntry()
                zip.finish()
                zip.flush()
            }

            currentCoroutineContext().ensureActive()
            if (sink is NexoBackupEncryptedOutputStream) sink.finish()
            output.flush()
            phase = "export_complete"
            onPhase(phase)
            reportProgress(force = true)

            NexoBackupSummary(
                providerCount = captured.providerCount,
                modelCount = captured.modelCount,
                conversationCount = captured.conversationCount,
                messageCount = captured.messageCount,
                memoryBytes = captured.memoryBytes,
                characterCount = captured.characterCount,
                privateFileCount = writtenFiles,
                privateBytes = writtenBytes,
                encrypted = secret != null,
                fullArchive = true,
                sourceApplicationId = NexoProduct.APPLICATION_ID,
                sourceVersionName = versionName,
                migrationSchemaVersion = NexoProduct.DATA_SCHEMA_VERSION,
                selectedModules = selectedModules,
                moduleItemCounts = perModuleCounts,
                moduleBytes = perModuleBytes,
                excludedLinuxBytes = scanSnapshot.excludedLinuxBytes,
                excludedLocalModelBytes = scanSnapshot.excludedLocalModelBytes,
            )
        } catch (failure: Throwable) {
            if (failure !is CancellationException) {
                AndroidAgentLogger.error(
                    "Switch-phone backup export failed: phase=$phase type=${failure.safeLogType()}\n${failure.safeStackTrace()}",
                )
            }
            throw failure
        }
    }

    private fun moduleHasSecrets(
        module: BackupModuleId,
        secrets: PortableSecretsBundle,
        context: Context,
    ): Boolean = when (module) {
        BackupModuleId.MODELS_AND_CREDENTIALS ->
            secrets.providerApiKeys.isNotEmpty() ||
                secrets.providerCredentials.isNotEmpty() ||
                PortableSecretsBundle(speechCredentials = secrets.speechCredentials).hasCredentials() ||
                PortableSecretsBundle(cloudToolsCredentials = secrets.cloudToolsCredentials).hasCredentials() ||
                settings.hasCachedRuntimeApiKey(context)
        BackupModuleId.NEXO_PLUGINS -> secrets.plugin2Secrets.isNotEmpty()
        BackupModuleId.SKILLS_AND_MCP ->
            secrets.mcpBearerTokens.isNotEmpty() ||
                secrets.mcpProtectedCredentials.isNotEmpty() ||
                secrets.mcpOAuthCredentials.isNotEmpty() ||
                secrets.mcpOAuthCustodianSecrets.isNotEmpty() ||
                secrets.apiConnectorCredentials.isNotEmpty() ||
                secrets.connectorCredentials.isNotEmpty() ||
                secrets.mailCredentials.isNotEmpty() ||
                secrets.cloudDriveCredentials.isNotEmpty() ||
                secrets.a2aBearerTokens.isNotEmpty() ||
                !secrets.a2aInboundToken.isNullOrBlank()
        else -> false
    }
}
