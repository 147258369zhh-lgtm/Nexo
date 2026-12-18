package io.github.mangi.nexo.application.backup

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.room.withTransaction
import io.github.mangi.nexo.agent.auth.EncryptedProviderCredentialStorage
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.ConnectorCredentialAliases
import io.github.mangi.nexo.agent.connector.MailDirectory
import io.github.mangi.nexo.agent.mcp.McpOAuthBinding
import io.github.mangi.nexo.agent.mcp.McpOAuthProvider
import io.github.mangi.nexo.agent.mcp.mcpOAuthHttpsUrl
import io.github.mangi.nexo.agent.mcp.oauthCredential
import io.github.mangi.nexo.agent.plugin2.Plugin2SecretStore
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.repository.ApiConnectorCredentialTransfer
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.NexoBackupFileTree
import io.github.mangi.nexo.data.repository.NexoBackupJsonStreams
import io.github.mangi.nexo.data.repository.PortableSecretsRestore
import io.github.mangi.nexo.data.repository.ProviderApiKeyCipher
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoCoreDatabase
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.json.JSONObject

/**
 * Rollback snapshot/journal helpers and destination-device Keystore secret re-encryption.
 */
internal object SwitchPhoneRestoreRollback {
    const val ROLLBACK_JOURNAL_NAME = "rollback-journal.json"
    private val json = NexoBackupJsonStreams.json

    @Volatile
    @VisibleForTesting
    internal var beforeSnapshotUnitCopy: ((relativePath: String) -> Unit)? = null

    @Serializable
    data class RollbackJournal(
        val touchedDatabases: List<String>,
        val originalDatabases: List<String>,
        val resourceUnits: List<String>,
        val originalResourceUnits: List<String>,
    )

    fun captureRollbackSnapshot(
        context: Context,
        rollback: File,
        staged: File,
        selectedModules: Set<BackupModuleId>,
        payloads: Map<BackupModuleId, SwitchPhoneModulePayload>,
        includeNotepad: Boolean,
    ): RollbackJournal {
        val touchedDbs = buildList {
            if (selectedModules.any { SwitchPhoneModuleLayout.coreTablesInInsertOrder(it, includeNotepad).isNotEmpty() }) {
                add(DatabaseRegistry.CORE_DB_NAME)
            }
            if (BackupModuleId.TASKS_AND_AUTOMATION in selectedModules) add(DatabaseRegistry.AUTOMATION_DB_NAME)
            if (BackupModuleId.SKILLS_AND_MCP in selectedModules) add(DatabaseRegistry.A2A_DB_NAME)
        }
        val dbBackupDir = File(rollback, "databases").apply { mkdirs() }
        val existingDbs = mutableListOf<String>()
        touchedDbs.forEach { dbName ->
            val live = context.getDatabasePath(dbName)
            if (live.isFile) {
                existingDbs += dbName
                listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
                    val src = File("${live.path}$suffix")
                    if (src.isFile) src.copyTo(File(dbBackupDir, "$dbName$suffix"), overwrite = true)
                }
            }
        }
        val prefsToRollback = payloads.values.flatMap { it.prefs }.map { it.name }.distinct()
        val prevPrefs = prefsToRollback.map { SwitchPhoneModuleLayout.dumpSharedPreferences(context, it) }
        File(rollback, "prefs.json").writeText(json.encodeToString(prevPrefs), Charsets.UTF_8)

        val filesDir = context.filesDir
        val resourceUnits = computeResourceSwapUnits(filesDir, staged, selectedModules, payloads, includeNotepad)
        val originalUnits = mutableListOf<String>()
        // Non-destructive copy during STATE_PENDING: live filesDir stays 100% intact until
        // STATE_APPLYING is durably persisted. If any copy fails or the process crashes mid-loop,
        // live user data was never moved or deleted.
        resourceUnits.forEach { rel ->
            val live = File(filesDir, rel)
            if (Files.exists(live.toPath(), NOFOLLOW_LINKS)) {
                NexoBackupFileTree.requireSafeParents(context.dataDir, live.toPath())
                beforeSnapshotUnitCopy?.invoke(rel)
                val dst = File(rollback, "files/$rel")
                copyTreeNoFollow(live, dst)
                originalUnits += rel
            }
        }
        return RollbackJournal(
            touchedDatabases = touchedDbs,
            originalDatabases = existingDbs,
            resourceUnits = resourceUnits,
            originalResourceUnits = originalUnits,
        )
    }

    /**
     * Clears live target units strictly AFTER STATE_APPLYING and the rollback journal are durable,
     * so stale files from the previous installation do not bleed into the restored module trees.
     */
    fun clearLiveResourceUnits(context: Context, journal: RollbackJournal) {
        val filesDir = context.filesDir
        journal.resourceUnits.forEach { rel ->
            // The browser store needs live history for a field-level replacement.
            if (rel == SwitchPhoneBookmarks.RELATIVE_FILE) return@forEach
            val live = File(filesDir, rel)
            if (Files.exists(live.toPath(), NOFOLLOW_LINKS)) {
                NexoBackupFileTree.requireSafeParents(context.dataDir, live.toPath())
                NexoBackupFileTree.delete(live)
            }
        }
    }

    /**
     * Defensive recovery for an unjournaled `rollback/files` tree left under `STATE_PENDING`
     * (e.g., an interrupted pre-fix move): rescues only paths missing from live `filesDir` and
     * never overwrites existing live files.
     */
    fun rescueMissingLiveUnitsFromUnjournaledRollback(context: Context, rollback: File) {
        val rollbackFiles = File(rollback, "files")
        if (!Files.isDirectory(rollbackFiles.toPath(), NOFOLLOW_LINKS)) return
        val basePath = rollbackFiles.toPath().toAbsolutePath().normalize()
        val filesDir = context.filesDir
        Files.walkFileTree(basePath, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir == basePath) return FileVisitResult.CONTINUE
                if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                val rel = basePath.relativize(dir).toString().replace(File.separatorChar, '/')
                val live = File(filesDir, rel)
                NexoBackupFileTree.requireSafeParents(context.dataDir, live.toPath())
                if (!Files.exists(live.toPath(), NOFOLLOW_LINKS)) {
                    moveReplacing(dir.toFile(), live)
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val rel = basePath.relativize(file).toString().replace(File.separatorChar, '/')
                val live = File(filesDir, rel)
                NexoBackupFileTree.requireSafeParents(context.dataDir, live.toPath())
                if (!Files.exists(live.toPath(), NOFOLLOW_LINKS)) {
                    moveReplacing(file.toFile(), live)
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    fun rollbackFromJournal(context: Context, rollback: File, journalFile: File) {
        DatabaseRegistry.closeAllForRestore()
        val raw = NexoRestoreLock.readControl(journalFile) ?: return
        val journal = json.decodeFromString<RollbackJournal>(raw)
        val dbBackupDir = File(rollback, "databases")
        journal.touchedDatabases.forEach { dbName ->
            val live = context.getDatabasePath(dbName)
            listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
                Files.deleteIfExists(File("${live.path}$suffix").toPath())
            }
            if (dbName in journal.originalDatabases) {
                listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
                    val backup = File(dbBackupDir, "$dbName$suffix")
                    if (backup.isFile) {
                        live.parentFile?.mkdirs()
                        backup.copyTo(File("${live.path}$suffix"), overwrite = true)
                    }
                }
            }
        }
        val filesDir = context.filesDir
        journal.resourceUnits.forEach { rel ->
            val live = File(filesDir, rel)
            val prev = File(rollback, "files/$rel")
            NexoBackupFileTree.requireSafeParents(context.dataDir, live.toPath())
            if (Files.exists(prev.toPath(), NOFOLLOW_LINKS)) {
                NexoBackupFileTree.delete(live)
                moveReplacing(prev, live)
            } else if (rel !in journal.originalResourceUnits) {
                NexoBackupFileTree.delete(live)
            }
        }
        val prefsFile = File(rollback, "prefs.json")
        if (prefsFile.isFile) {
            val prevPrefs = json.decodeFromString<List<LogicalPrefsSnapshot>>(prefsFile.readText(Charsets.UTF_8))
            prevPrefs.forEach { SwitchPhoneModuleLayout.restoreSharedPreferences(context, it) }
        }
    }

    fun stageEncryptedSecrets(
        rawSecretBytes: ByteArray,
        destination: File,
        providerKeyCipher: ProviderApiKeyCipher,
        secretsWrapper: RestoreSecretsKeystoreWrapper,
    ) {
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

    suspend fun applyStagedSecretsBundle(
        context: Context,
        secretsFile: File,
        providerKeyCipher: ProviderApiKeyCipher,
        secretsWrapper: RestoreSecretsKeystoreWrapper,
        secretStores: BackupSecretStores = BackupSecretStores.default(context, providerKeyCipher),
    ) {
        val rawBytes = secretsWrapper.unwrapFromFile(secretsFile)
        val bundle = try {
            json.decodeFromString<PortableSecretsBundle>(rawBytes.toString(Charsets.UTF_8))
        } finally {
            rawBytes.fill(0)
        }
        val selected = bundle.selectedModules.mapNotNull(BackupModuleId::fromWireId).toSet()
        val effectiveCipher = secretStores.providerKeyCipher
        val providerStorage = EncryptedProviderCredentialStorage(context)
        val mcpStorage = secretStores.mcpSecretStore
        val oauthStore = secretStores.mcpOAuthStore
        val a2aStorage = secretStores.a2aSecretStore
        val connectorConfig = secretStores.connectorConfigStore(context)
        val connectorIds = runCatching { connectorConfig.load().map { it.id }.toSet() }.getOrDefault(emptySet())

        val failures = PortableSecretsRestore.run(
            listOf(
                "providers" to { bundle.providerCredentials.forEach(providerStorage::write) },
                "provider_api_keys" to {
                    val ciphertexts = linkedMapOf<String, String>()
                    ciphertexts.putAll(bundle.restoredProviderApiKeyCiphertexts)
                    bundle.providerApiKeys.forEach { (id, plainKey) ->
                        if (plainKey.isNotEmpty() && id !in ciphertexts) {
                            ciphertexts[id] = effectiveCipher.encrypt(id, plainKey)
                        }
                    }
                    if (ciphertexts.isNotEmpty()) {
                        val db = NexoCoreDatabase.get(context)
                        db.withTransaction {
                            ciphertexts.forEach { (id, ciphertext) ->
                                db.providerDao().setApiKeyCiphertext(id, ciphertext)
                            }
                        }
                    }
                },
                "mcp" to { bundle.mcpBearerTokens.forEach(mcpStorage::setBearerToken) },
                "mcp_protected" to {
                    bundle.mcpProtectedCredentials.forEach { (serverId, entry) ->
                        val credential = when (entry.authorizationType) {
                            McpAuthorizationType.HEADERS -> McpCredential.Headers(entry.values)
                            McpAuthorizationType.STDIO_ENV -> McpCredential.StdioEnvironment(entry.values)
                            McpAuthorizationType.URL_KEY -> {
                                val paramName = entry.parameterName.orEmpty()
                                val paramVal = entry.parameterValue.orEmpty()
                                if (paramName.isBlank() || paramVal.isBlank()) null
                                else McpCredential.UrlKey(paramName, paramVal)
                            }
                            else -> null
                        }
                        if (credential != null) {
                            mcpStorage.setProtectedCredential(serverId, entry.endpoint, credential)
                            mcpStorage.setCredentialGeneration(serverId, UUID.randomUUID().toString())
                        }
                    }
                },
                "mcp_oauth" to {
                    bundle.mcpOAuthCredentials.forEach { (serverId, entry) ->
                        val binding = McpOAuthBinding(
                            resource = entry.resource,
                            issuer = entry.issuer,
                            clientId = entry.clientId,
                            redirectUri = entry.redirectUri,
                            tokenEndpoint = mcpOAuthHttpsUrl(entry.tokenEndpoint),
                        )
                        val provider = McpOAuthProvider(
                            binding = binding,
                            authorizationEndpoint = mcpOAuthHttpsUrl(entry.authorizationEndpoint),
                            defaultScopes = emptyList(),
                            requiresIssuerInCallback = false,
                        )
                        val credential = oauthCredential(
                            binding = binding,
                            access = entry.accessToken,
                            refresh = entry.refreshToken,
                            expires = entry.expiresAtMillis,
                            scopes = entry.scopes,
                        )
                        val bindingJson = JSONObject()
                            .put("issuer", entry.issuer)
                            .put("clientId", entry.clientId)
                            .put("redirectUri", entry.redirectUri)
                            .put("authorizationEndpoint", entry.authorizationEndpoint)
                            .put("tokenEndpoint", entry.tokenEndpoint)
                            .toString()
                        mcpStorage.setOAuthBinding(serverId, entry.createdAt, entry.resource, bindingJson)
                        oauthStore.save(serverId, provider, credential)
                        mcpStorage.setCredentialGeneration(serverId, UUID.randomUUID().toString())
                    }
                    bundle.mcpOAuthCustodianSecrets.forEach { (serverId, secret) ->
                        if (serverId.isNotBlank() && secret.isNotBlank()) {
                            mcpStorage.setBearerToken(
                                "${SwitchPhoneModuleLayout.OAUTH_CUSTODIAN_KEY_PREFIX}$serverId",
                                secret,
                            )
                        }
                    }
                },
                "api_connectors" to {
                    ApiConnectorCredentialTransfer.restore(context, bundle.apiConnectorCredentials, mcpStorage)
                },
                "connectors" to {
                    bundle.connectorCredentials.filterKeys { it in connectorIds }
                        .forEach { (id, token) ->
                            connectorConfig.updateToken(id, token, identityChanged = false)
                        }
                },
                "mail" to {
                    bundle.mailCredentials.forEach { (presetId, payload) ->
                        if (payload.isBlank()) return@forEach
                        val preset = MailDirectory.find(presetId)
                        if (preset != null) {
                            ConnectorCredentialAliases.mail(preset).save(a2aStorage, payload)
                        } else if (SwitchPhoneModuleLayout.MAIL_PRESET_ID_PATTERN.matches(presetId)) {
                            a2aStorage.saveReplacing("nexo-mail.$presetId", payload, "eta-mail.$presetId")
                        }
                    }
                },
                "cloud_drive" to {
                    bundle.cloudDriveCredentials.forEach { (code, payload) ->
                        if (payload.isBlank()) return@forEach
                        val provider = CloudDriveCapabilityBusAdapter.parseProvider(code) ?: return@forEach
                        ConnectorCredentialAliases.drive(provider).save(a2aStorage, payload)
                    }
                },
                "a2a" to {
                    bundle.a2aBearerTokens.forEach { (alias, token) ->
                        if (token.isNotBlank()) a2aStorage.save(alias, token)
                    }
                    bundle.a2aInboundToken?.takeIf(String::isNotBlank)?.let { token ->
                        a2aStorage.save("a2a-inbound-v1", token)
                    }
                },
                "speech" to {
                    bundle.speechCredentials?.takeIf { PortableSecretsBundle(speechCredentials = it).hasCredentials() }
                        ?.let { SpeechSettingsRepository.saveCredentials(context, it) }
                },
                "cloud_tools" to {
                    bundle.cloudToolsCredentials?.takeIf { PortableSecretsBundle(cloudToolsCredentials = it).hasCredentials() }
                        ?.let { CloudToolsSettingsRepository.saveCredentials(context, it) }
                },
                "plugin2" to {
                    if (BackupModuleId.NEXO_PLUGINS in selected || bundle.plugin2Secrets.isNotEmpty()) {
                        val secretPrefs = context.getSharedPreferences(
                            SwitchPhoneModuleLayout.PLUGIN2_SECRETS_NAME,
                            Context.MODE_PRIVATE,
                        )
                        check(secretPrefs.edit().clear().commit()) { "无法清理旧插件密钥" }
                        val store = Plugin2SecretStore(context)
                        bundle.plugin2Secrets.forEach { (fullKey, value) ->
                            val sep = fullKey.indexOf("::")
                            if (sep > 0 && sep + 2 < fullKey.length && value.isNotEmpty()) {
                                store.set(fullKey.substring(0, sep), fullKey.substring(sep + 2), value)
                            }
                        }
                    }
                },
            ),
        )
        if (failures.isNotEmpty()) {
            failures.forEach { f ->
                AndroidAgentLogger.warn("Switch-phone secret section failed: section=${f.section} type=${f.error.safeLogType()}")
            }
            throw IOException("备份凭据尚未完整恢复：${failures.joinToString { it.section }}")
        }
        if (secretsFile.exists() && !secretsFile.delete()) {
            throw IOException("迁移凭据已恢复，但临时加密文件清理失败")
        }
        AndroidAgentLogger.info("Switch-phone portable credentials re-encrypted to destination Keystore")
    }

    fun copyTreeNoFollow(source: File, target: File) {
        val srcRoot = source.toPath()
        val dstRoot = target.toPath()
        val rootAttrs = Files.readAttributes(srcRoot, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (rootAttrs.isSymbolicLink) {
            target.parentFile?.mkdirs()
            Files.deleteIfExists(dstRoot)
            Files.createSymbolicLink(dstRoot, Files.readSymbolicLink(srcRoot))
            return
        }
        if (rootAttrs.isRegularFile) {
            target.parentFile?.mkdirs()
            Files.copy(srcRoot, dstRoot, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
            return
        }
        if (!rootAttrs.isDirectory) return

        val dirModes = linkedMapOf<Path, Int>()
        Files.walkFileTree(srcRoot, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                val relative = srcRoot.relativize(dir)
                val destDir = dstRoot.resolve(relative)
                if (attrs.isSymbolicLink) {
                    destDir.parent?.let { Files.createDirectories(it) }
                    Files.deleteIfExists(destDir)
                    Files.createSymbolicLink(destDir, Files.readSymbolicLink(dir))
                    return FileVisitResult.SKIP_SUBTREE
                }
                Files.createDirectories(destDir)
                NexoBackupFileTree.mode(dir)?.let { dirModes[destDir] = it }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val relative = srcRoot.relativize(file)
                val destFile = dstRoot.resolve(relative)
                destFile.parent?.let { Files.createDirectories(it) }
                if (attrs.isSymbolicLink) {
                    Files.deleteIfExists(destFile)
                    Files.createSymbolicLink(destFile, Files.readSymbolicLink(file))
                } else if (attrs.isRegularFile) {
                    Files.copy(file, destFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
                }
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                val destDir = dstRoot.resolve(srcRoot.relativize(dir))
                dirModes.remove(destDir)?.let { mode ->
                    runCatching { NexoBackupFileTree.setMode(destDir, mode or 0x1c0) }
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    fun moveReplacing(source: File, target: File) {
        target.parentFile?.mkdirs()
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun computeResourceSwapUnits(
        filesDir: File,
        staged: File,
        selectedModules: Set<BackupModuleId>,
        payloads: Map<BackupModuleId, SwitchPhoneModulePayload>,
        includeNotepad: Boolean,
    ): List<String> {
        val units = linkedSetOf<String>()
        if (payloads[BackupModuleId.APP_SETTINGS]?.browserBookmarks?.initialized == true) {
            units += SwitchPhoneBookmarks.RELATIVE_FILE
        }
        selectedModules.forEach { module ->
            val declaredRoots = (
                SwitchPhoneModuleLayout.resourceRoots(filesDir, module, includeNotepad) +
                    payloads[module]?.resourceRoots.orEmpty()
                ).distinct()
            declaredRoots.forEach { root ->
                if (module == BackupModuleId.APP_SETTINGS && root == "workflow-state") {
                    listOf(
                        File(filesDir, "workflow-state"),
                        File(staged, "${SwitchPhoneModuleLayout.resourceEntryPrefix(module)}workflow-state"),
                    ).forEach { dir ->
                        if (Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) {
                            dir.listFiles().orEmpty()
                                .filter { it.name != "automation-results" }
                                .sortedBy { it.name }
                                .forEach { child -> units += "workflow-state/${child.name}" }
                        }
                    }
                } else if (module == BackupModuleId.WORKSPACE_FILES && root != "workspace-artifacts.json") {
                    units += SwitchPhoneModuleLayout.workspaceRelativePath(filesDir)
                } else {
                    units += root
                }
            }
        }
        return units.toList()
    }
}
