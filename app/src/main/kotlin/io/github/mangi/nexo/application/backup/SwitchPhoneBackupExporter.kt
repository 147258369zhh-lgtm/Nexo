package io.github.mangi.nexo.application.backup

import android.content.Context
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import io.github.mangi.nexo.BuildConfig
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.core.safeStackTrace
import io.github.mangi.nexo.data.repository.ConversationAttachmentDrafts
import io.github.mangi.nexo.data.repository.ConversationDraftRepository
import io.github.mangi.nexo.data.repository.NexoBackupCompression
import io.github.mangi.nexo.data.repository.NexoBackupEncryptedOutputStream
import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.data.repository.NexoBackupFileTree
import io.github.mangi.nexo.data.repository.NexoBackupJsonStreams
import io.github.mangi.nexo.data.repository.NexoBackupMigration
import io.github.mangi.nexo.data.repository.NexoBackupProgress
import io.github.mangi.nexo.data.repository.NexoBackupSummary
import io.github.mangi.nexo.data.repository.ProviderApiKeyCipher
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.NexoProduct
import java.io.File
import java.io.OutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
internal object SwitchPhoneBackupExporter {
    private const val MAX_ENTRIES = SwitchPhoneBackupVerifier.MAX_ENTRIES
    private const val MAX_ARCHIVE_BYTES = SwitchPhoneBackupVerifier.MAX_ARCHIVE_BYTES
    private const val MAX_MANIFEST_BYTES = SwitchPhoneBackupVerifier.MAX_MANIFEST_BYTES
    private const val MAX_SECRETS_BYTES = SwitchPhoneBackupVerifier.MAX_SECRETS_BYTES
    private const val STREAM_BUFFER_BYTES = 256 * 1024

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
        secretStores: BackupSecretStores = BackupSecretStores.default(context, providerKeyCipher),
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
            if (secret == null && SwitchPhoneBackupScanner.requiresPasswordForSelection(appContext, selectedModules)) {
                throw NexoBackupException("所选模块包含 API 密钥或登录凭据，请设置备份密码")
            }
            val portableSecrets = SwitchPhoneModuleLayout.capturePortableSecrets(
                context = appContext,
                selectedModules = selectedModules,
                providerKeyCipher = secretStores.providerKeyCipher,
                secretStores = secretStores,
            )
            val hasSecrets = portableSecrets.hasCredentials() ||
                (BackupModuleId.MODELS_AND_CREDENTIALS in selectedModules && SwitchPhoneModuleLayout.hasCachedRuntimeApiKey(appContext))
            if (secret == null && hasSecrets) throw NexoBackupException("所选模块包含 API 密钥或登录凭据，请设置备份密码")
            val scanSnapshot = SwitchPhoneBackupScanner.scan(appContext, includeNotepad = includeNotepad)
            phase = "logical_snapshot"; onPhase(phase); reportProgress(force = true)
            val captured = captureModulePayloads(appContext, orderedModules, includeNotepad)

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
                    val payloadEntry = writeBytesEntry(
                        zip, SwitchPhoneModuleLayout.modulePayloadEntry(module), module,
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
                    val resourceFilesCount = writeModuleResources(
                        zip, appContext.filesDir, module, includeNotepad, secret != null, entries,
                        { entries.size }, { writtenBytes },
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
                        val secretEntry = writeBytesEntry(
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
                    sha256 = SwitchPhoneModuleLayout.moduleSha256(members),
                )
            }
            val manifest = SwitchPhoneBackupManifest(
                exportedAt = System.currentTimeMillis(),
                appVersion = BuildConfig.VERSION_NAME,
                sourceApplicationId = NexoProduct.APPLICATION_ID,
                migrationSchemaVersion = NexoProduct.DATA_SCHEMA_VERSION,
                encrypted = secret != null,
                selectedModules = orderedModules.map { it.wireId },
                includeNotepad = includeNotepad,
                excludedLinuxBytes = scanSnapshot.excludedLinuxBytes,
                excludedLocalModelBytes = scanSnapshot.excludedLocalModelBytes,
                databaseVersions = SwitchPhoneModuleLayout.currentBackedUpDatabaseVersions(),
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
                sourceVersionName = BuildConfig.VERSION_NAME,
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

    private suspend fun captureModulePayloads(
        context: Context,
        orderedModules: List<BackupModuleId>,
        includeNotepad: Boolean,
    ): CapturedModules {
        val coreModules = orderedModules.filter {
            SwitchPhoneModuleLayout.coreTablesInInsertOrder(it, includeNotepad).isNotEmpty()
        }
        val coreTablesByModule = linkedMapOf<BackupModuleId, List<LogicalTableSnapshot>>()
        var providerIds = emptyList<String>()

        if (coreModules.isNotEmpty()) {
            DatabaseRegistry.withCoreReadSnapshot(context) { coreDb ->
                val sqlite = coreDb.openHelper.readableDatabase
                coreModules.forEach { module ->
                    val redactions = if (module == BackupModuleId.MODELS_AND_CREDENTIALS) {
                        mapOf("model_providers" to setOf("api_key", "api_key_ciphertext"))
                    } else emptyMap()
                    coreTablesByModule[module] = LogicalSqlSnapshot.dumpTables(
                        db = sqlite,
                        databaseName = DatabaseRegistry.CORE_DB_NAME,
                        tables = SwitchPhoneModuleLayout.coreTablesInInsertOrder(module, includeNotepad),
                        columnRedactions = redactions,
                    )
                }
                if (BackupModuleId.MODELS_AND_CREDENTIALS in coreModules) {
                    providerIds = coreDb.providerDao().providers().map { it.provider.id }
                }
            }
        }

        val automationTables = if (BackupModuleId.TASKS_AND_AUTOMATION in orderedModules) {
            DatabaseRegistry.withAutomationReadSnapshot(context) { autoDb ->
                LogicalSqlSnapshot.dumpTables(
                    db = autoDb.openHelper.readableDatabase,
                    databaseName = DatabaseRegistry.AUTOMATION_DB_NAME,
                    tables = SwitchPhoneModuleLayout.automationTablesToExport(BackupModuleId.TASKS_AND_AUTOMATION),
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
            val prefs = SwitchPhoneModuleLayout.sharedPreferencesNames(module).map { prefName ->
                SwitchPhoneModuleLayout.dumpSharedPreferences(
                    context = context,
                    name = prefName,
                    scrubRuntimeApiKey = prefName == SwitchPhoneModuleLayout.AGENT_PREFS_NAME,
                )
            }
            val modelSettings = if (module == BackupModuleId.MODELS_AND_CREDENTIALS) {
                SwitchPhoneModuleLayout.captureModelSettings(providerIds)
            } else null
            val appSettings = if (module == BackupModuleId.APP_SETTINGS) {
                SwitchPhoneModuleLayout.captureAppSettings()
            } else null
            val approvalEvidence = if (module == BackupModuleId.APP_SETTINGS) {
                runCatching { ApprovalLearningStore(context).exportEvidence() }.getOrNull()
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
                resourceRoots = SwitchPhoneModuleLayout.resourceRoots(filesDir, module, includeNotepad),
                browserBookmarks = if (module == BackupModuleId.APP_SETTINGS) SwitchPhoneBookmarks.capture(filesDir) else null,
            ).also { SwitchPhoneBackupVerifier.verifyLibraryData(module, it, SWITCH_BACKUP_SCHEMA_VERSION) }
        }

        val modelsTables = coreTablesByModule[BackupModuleId.MODELS_AND_CREDENTIALS].orEmpty()
        val convTables = coreTablesByModule[BackupModuleId.CONVERSATIONS_AND_BRANCHES].orEmpty()
        val memoryDir = File(filesDir, "memory")
        val memoryFileBytes = if (BackupModuleId.MEMORY_AND_PERSONA in orderedModules && memoryDir.isDirectory) {
            memoryDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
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

    private suspend fun writeModuleResources(
        zip: ZipOutputStream,
        filesDir: File,
        module: BackupModuleId,
        includeNotepad: Boolean,
        encrypted: Boolean,
        entries: MutableList<SwitchPhoneEntryManifest>,
        currentEntryCount: () -> Int,
        currentTotalBytes: () -> Long,
        onBytes: (Int) -> Unit,
        onFile: () -> Unit,
    ): Int {
        val basePath = filesDir.toPath().toAbsolutePath().normalize()
        val workspaceRel = SwitchPhoneModuleLayout.workspaceRelativePath(filesDir)
        val roots = SwitchPhoneModuleLayout.resourceRoots(filesDir, module, includeNotepad)
        val prefix = SwitchPhoneModuleLayout.resourceEntryPrefix(module)
        var exportedFiles = 0

        for (rootRel in roots) {
            val target = File(filesDir, rootRel)
            val targetPath = target.toPath()
            if (!Files.exists(targetPath, NOFOLLOW_LINKS)) continue
            val rootAttrs = Files.readAttributes(targetPath, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (rootAttrs.isSymbolicLink) continue

            suspend fun emitRegularFile(filePath: Path, attrs: BasicFileAttributes) {
                currentCoroutineContext().ensureActive()
                if (currentEntryCount() >= MAX_ENTRIES - 4) {
                    throw NexoBackupException("备份条目超过上限，请清理后重试")
                }
                val relToFiles = basePath.relativize(filePath).toString().replace(File.separatorChar, '/')
                if (SwitchPhoneModuleLayout.isExcludedResourceRelativePath(module, relToFiles)) return
                val logicalRel = if (module == BackupModuleId.WORKSPACE_FILES &&
                    (relToFiles == workspaceRel || relToFiles.startsWith("$workspaceRel/"))
                ) {
                    "workspace" + relToFiles.removePrefix(workspaceRel)
                } else {
                    relToFiles
                }
                val archivePath = SwitchPhoneModuleLayout.normalizeArchiveEntry(prefix + logicalRel)
                if (SwitchPhoneModuleLayout.isForbiddenArchivePath(archivePath)) return
                if (attrs.size() > MAX_ARCHIVE_BYTES - currentTotalBytes()) {
                    throw NexoBackupException("备份内容超过 8 GiB 限制，请清理后重试")
                }
                entries += writeFileEntry(
                    zip = zip,
                    archivePath = archivePath,
                    module = module,
                    file = filePath.toFile(),
                    encrypted = encrypted,
                    maxBytes = attrs.size(),
                    onBytes = onBytes,
                )
                exportedFiles++
                onFile()
            }

            if (rootAttrs.isRegularFile) {
                emitRegularFile(targetPath, rootAttrs)
            } else if (rootAttrs.isDirectory) {
                val collected = mutableListOf<Pair<Path, BasicFileAttributes>>()
                Files.walkFileTree(targetPath, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                        val rel = basePath.relativize(dir).toString().replace(File.separatorChar, '/')
                        if (rel.isNotEmpty() && SwitchPhoneModuleLayout.isExcludedResourceRelativePath(module, rel)) {
                            return FileVisitResult.SKIP_SUBTREE
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (!attrs.isRegularFile || attrs.isSymbolicLink) return FileVisitResult.CONTINUE
                        collected += file to attrs
                        return FileVisitResult.CONTINUE
                    }
                })
                collected.sortedBy { it.first.toString() }.forEach { (filePath, attrs) ->
                    emitRegularFile(filePath, attrs)
                }
            }
        }
        return exportedFiles
    }

    private fun writeBytesEntry(
        zip: ZipOutputStream,
        path: String,
        module: BackupModuleId,
        bytes: ByteArray,
        encrypted: Boolean,
        moduleIdOverride: String? = null,
    ): SwitchPhoneEntryManifest {
        val normalized = SwitchPhoneModuleLayout.normalizeArchiveEntry(path)
        if (SwitchPhoneModuleLayout.isForbiddenArchivePath(normalized)) {
            throw NexoBackupException("禁止归档的条目路径：$normalized")
        }
        zip.putNextEntry(ZipEntry(normalized))
        zip.write(bytes)
        zip.closeEntry()
        return SwitchPhoneEntryManifest(
            path = normalized,
            moduleId = moduleIdOverride ?: module.wireId,
            size = bytes.size.toLong(),
            sha256 = SwitchPhoneModuleLayout.sha256Hex(bytes),
            category = SwitchPhoneModuleLayout.migrationCategoryFor(module, normalized, encrypted).name,
        )
    }

    private suspend fun writeFileEntry(
        zip: ZipOutputStream,
        archivePath: String,
        module: BackupModuleId,
        file: File,
        encrypted: Boolean,
        maxBytes: Long,
        onBytes: (Int) -> Unit,
    ): SwitchPhoneEntryManifest {
        zip.putNextEntry(ZipEntry(archivePath).apply { time = file.lastModified() })
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).buffered().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (count > maxBytes - size) {
                    throw NexoBackupException("备份期间文件大小发生变化，请稍后重试")
                }
                zip.write(buffer, 0, count)
                digest.update(buffer, 0, count)
                size += count
                onBytes(count)
            }
        }
        zip.closeEntry()
        return SwitchPhoneEntryManifest(
            path = archivePath,
            moduleId = module.wireId,
            size = size,
            sha256 = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) },
            category = SwitchPhoneModuleLayout.migrationCategoryFor(module, archivePath, encrypted).name,
            mode = NexoBackupFileTree.mode(file.toPath()),
        )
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
                SwitchPhoneModuleLayout.hasCachedRuntimeApiKey(context)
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

    /**
     * Cross-process WAL-safe snapshot of `nexo_a2a.db` (shared with `:a2a`).
     * Configures a generous `busy_timeout`, requests a non-blocking `PASSIVE` WAL checkpoint,
     * reads inside a read-only transaction, and retries with bounded backoff if `:a2a` is busy.
     */
    private suspend fun captureA2ATablesWithRetry(context: Context): List<LogicalTableSnapshot> {
        val tables = SwitchPhoneModuleLayout.a2aTablesInInsertOrder(BackupModuleId.SKILLS_AND_MCP)
        val a2aDb = A2ADatabase.get(context)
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
        a2aDb: A2ADatabase,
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
                databaseName = DatabaseRegistry.A2A_DB_NAME,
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

    private data class CapturedModules(
        val payloads: Map<BackupModuleId, SwitchPhoneModulePayload>,
        val providerCount: Int,
        val modelCount: Int,
        val conversationCount: Int,
        val messageCount: Int,
        val memoryBytes: Int,
        val characterCount: Int,
    )
}
