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
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.repository.ApiConnectorCredentialTransfer
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.NexoBackupJsonStreams
import io.github.mangi.nexo.data.repository.PortableSecretsRestore
import io.github.mangi.nexo.data.repository.ProviderApiKeyCipher
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoCoreDatabase
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.serialization.encodeToString
import org.json.JSONObject

/**
 * Rollback snapshot/journal helpers and destination-device Keystore secret re-encryption.
 */
internal object SwitchPhoneRestoreRollback {
    private val json = NexoBackupJsonStreams.json

    @Volatile
    @VisibleForTesting
    internal var beforeSnapshotUnitCopy: ((relativePath: String) -> Unit)? = null

    fun captureRollbackSnapshot(
        context: Context,
        rollback: File,
        staged: File,
        selectedModules: Set<BackupModuleId>,
        payloads: Map<BackupModuleId, SwitchPhoneModulePayload>,
        includeNotepad: Boolean,
    ): SwitchPhoneRollbackFiles.RollbackJournal {
        val touchedDbs = buildList {
            if (selectedModules.any { SwitchPhoneModuleLayout.coreTablesInInsertOrder(it, includeNotepad).isNotEmpty() }) {
                add(DatabaseRegistry.CORE_DB_NAME)
            }
            if (BackupModuleId.TASKS_AND_AUTOMATION in selectedModules) add(DatabaseRegistry.AUTOMATION_DB_NAME)
            if (BackupModuleId.SKILLS_AND_MCP in selectedModules) add(DatabaseRegistry.A2A_DB_NAME)
        }
        return SwitchPhoneRollbackFiles.capture(
            context,
            rollback,
            touchedDbs,
            payloads.values.flatMap { it.prefs }.map { it.name }.distinct(),
            SwitchPhoneModuleLayout.resourceSwapUnits(
                context.filesDir, staged, selectedModules, payloads.mapValues { it.value.resourceRoots },
                payloads[BackupModuleId.APP_SETTINGS]?.browserBookmarks?.initialized == true, includeNotepad,
            ),
            beforeSnapshotUnitCopy,
        )
    }

    fun rollbackFromJournal(context: Context, rollback: File, journalFile: File) {
        SwitchPhoneRollbackFiles.rollbackFromJournal(
            context,
            rollback,
            journalFile,
            allowedDatabases = setOf(
                DatabaseRegistry.CORE_DB_NAME,
                DatabaseRegistry.AUTOMATION_DB_NAME,
                DatabaseRegistry.A2A_DB_NAME,
            ),
            archive = SwitchPhoneModuleLayout.archive,
            allowedPreferences = BackupModuleId.entries.flatMapTo(mutableSetOf(), SwitchPhoneModuleLayout::sharedPreferencesNames),
            closeDatabases = DatabaseRegistry::closeAllForRestore,
        )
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
                        secretStores.plugin2SecretStore.replaceFromBackup(bundle.plugin2Secrets)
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
}
