package io.github.mangi.nexo.application.backup

import android.content.Context
import io.github.mangi.nexo.agent.auth.EncryptedProviderCredentialStorage
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.ConnectorConfigStore
import io.github.mangi.nexo.agent.connector.MailDirectory
import io.github.mangi.nexo.agent.mcp.McpOAuthCredentialStore
import io.github.mangi.nexo.agent.plugin2.Plugin2SecretStore
import io.github.mangi.nexo.agent.plugin2.Plugin2Store
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.db.toDomain
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.repository.ApiConnectorCredentialTransfer
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.ConversationDraftRepository
import io.github.mangi.nexo.data.repository.McpSecretStore
import io.github.mangi.nexo.data.repository.ProviderApiKeyCipher
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.fork.a2a.A2AInboundConfigStore
import io.github.mangi.nexo.fork.a2a.A2ASecretStore
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.MediaArtifactStore
import io.github.mangi.nexo.storage.NexoCoreDatabase
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId

/**
 * Injectable credential store bundle for switch-phone backup capture and destination Keystore
 * re-encryption without modifying production Android Keystore aliases.
 */
internal class BackupSecretStores(
    val providerKeyCipher: ProviderApiKeyCipher,
    val mcpSecretStore: McpSecretStore,
    val mcpOAuthStore: McpOAuthCredentialStore,
    val a2aSecretStore: A2ASecretStore,
    val plugin2SecretStore: Plugin2SecretStore,
) {
    private val mcpTransfer = McpCredentialTransfer(mcpSecretStore, mcpOAuthStore)

    fun readProtected(server: McpServerSetting) = mcpTransfer.readProtected(server) { endpoint, cred ->
        when (cred) {
            is McpCredential.Headers -> PortableMcpProtectedCredential(
                authorizationType = McpAuthorizationType.HEADERS,
                endpoint = endpoint,
                values = cred.headers,
            )
            is McpCredential.StdioEnvironment -> PortableMcpProtectedCredential(
                authorizationType = McpAuthorizationType.STDIO_ENV,
                endpoint = endpoint,
                values = cred.values,
            )
            is McpCredential.UrlKey -> PortableMcpProtectedCredential(
                authorizationType = McpAuthorizationType.URL_KEY,
                endpoint = endpoint,
                parameterName = cred.parameterName,
                parameterValue = cred.value,
            )
        }
    }

    fun readOAuth(server: McpServerSetting) = mcpTransfer.readOAuth(server) { credential, authorization, token ->
        val binding = credential.binding
        PortableMcpOAuthCredential(
            serverId = server.id,
            createdAt = server.createdAt,
            resource = binding.resource,
            issuer = binding.issuer,
            clientId = binding.clientId,
            redirectUri = binding.redirectUri,
            authorizationEndpoint = authorization,
            tokenEndpoint = token,
            accessToken = credential.accessToken,
            refreshToken = credential.refreshToken,
            expiresAtMillis = credential.expiresAtMillis,
            scopes = credential.scopes,
        )
    }

    fun writeProtected(serverId: String, value: PortableMcpProtectedCredential) =
        mcpTransfer.writeProtected(
            serverId = serverId,
            endpoint = value.endpoint,
            authorizationType = value.authorizationType,
            values = value.values,
            parameterName = value.parameterName,
            parameterValue = value.parameterValue,
        )

    fun writeOAuth(serverId: String, value: PortableMcpOAuthCredential) =
        mcpTransfer.writeOAuth(
            serverId = serverId,
            createdAt = value.createdAt,
            resource = value.resource,
            issuer = value.issuer,
            clientId = value.clientId,
            redirectUri = value.redirectUri,
            authorizationEndpoint = value.authorizationEndpoint,
            tokenEndpoint = value.tokenEndpoint,
            accessToken = value.accessToken,
            refreshToken = value.refreshToken,
            expiresAtMillis = value.expiresAtMillis,
            scopes = value.scopes,
        )

    fun connectorConfigStore(context: Context): ConnectorConfigStore =
        ConnectorConfigStore(context.applicationContext, a2aSecretStore)

    fun connectorTransfer(layout: SwitchPhoneLayout) = ConnectorCredentialTransfer(
        storage = a2aSecretStore,
        mailPresets = { MailDirectory.providers },
        presetIdPattern = layout.MAIL_PRESET_ID_PATTERN,
        providerCode = CloudDriveCapabilityBusAdapter::providerCode,
        parseProvider = CloudDriveCapabilityBusAdapter::parseProvider,
        warn = AndroidAgentLogger::warn,
    )

    fun a2aInboundConfigStore(context: Context): A2AInboundConfigStore =
        A2AInboundConfigStore(context.applicationContext, a2aSecretStore)

    companion object {
        fun default(
            context: Context,
            providerKeyCipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context),
            plugin2SecretStore: Plugin2SecretStore = Plugin2SecretStore(context),
        ): BackupSecretStores {
            val app = context.applicationContext
            return BackupSecretStores(
                providerKeyCipher = providerKeyCipher,
                mcpSecretStore = McpSecretStore(app),
                mcpOAuthStore = McpOAuthCredentialStore(app),
                a2aSecretStore = A2ASecretStore(app),
                plugin2SecretStore = plugin2SecretStore,
            )
        }
    }
}

/**
 * Single source of truth for per-module logical tables, resource roots, exclusion policies,
 * SettingsDataStore / SharedPreferences codecs, and portable credential capture.
 */
internal object SwitchPhoneModuleLayout : SwitchPhoneLayout(
    archive = SwitchPhoneArchive(Plugin2Store.APPROVALS_DIRECTORY),
    mediaDirectory = MediaArtifactStore.MEDIA_DIR_NAME,
    draftPreferencesName = ConversationDraftRepository.PREFERENCES_NAME,
    workspace = TerminalPrivateStorage::workspace,
) {
    val payloadVerifier = SwitchPhonePayloadVerifier(this)

    val settings = SwitchPhoneSettings(SettingsDataStore, Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON, this)

    suspend fun capturePortableSecrets(
        context: Context,
        selectedModules: Set<BackupModuleId>,
        providerKeyCipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context),
        secretStores: BackupSecretStores = BackupSecretStores.default(context, providerKeyCipher),
    ): PortableSecretsBundle {
        val appContext = context.applicationContext
        var bundle = PortableSecretsBundle(selectedModules = selectedModules.map { it.wireId }.sorted())
        if (BackupModuleId.MODELS_AND_CREDENTIALS in selectedModules) {
            val providerStorage = EncryptedProviderCredentialStorage(appContext)
            bundle = captureProviderSecrets(
                dao = NexoCoreDatabase.get(appContext).providerDao(),
                cipher = secretStores.providerKeyCipher,
                providerStorage = providerStorage,
                speech = { SpeechSettingsRepository.credentials(appContext) },
                cloudTools = { CloudToolsSettingsRepository.credentials(appContext) },
                logger = AndroidAgentLogger,
            ).copy(selectedModules = bundle.selectedModules)
        }

        if (BackupModuleId.SKILLS_AND_MCP in selectedModules) {
            val mcpStorage = secretStores.mcpSecretStore
            bundle = bundle.withMcpSecrets(
                layout = this,
                servers = { NexoCoreDatabase.get(appContext).mcpServerDao().servers().map { it.toDomain() } },
                id = McpServerSetting::id,
                bearer = mcpStorage::bearerToken,
                readProtected = secretStores::readProtected,
                readOAuth = secretStores::readOAuth,
                preferenceKeys = {
                    appContext.getSharedPreferences(McpSecretStore.PREFERENCES_NAME, Context.MODE_PRIVATE).all.keys
                },
                logger = AndroidAgentLogger,
            )

            val apiConnectorCredentials = captureOptional {
                ApiConnectorCredentialTransfer.capture(appContext, mcpStorage).credentials
            }.getOrDefault(emptyMap())
            val connectorCredentials = captureOptional {
                secretStores.connectorConfigStore(appContext).exportCredentials()
            }.onFailure {
                AndroidAgentLogger.warn("Skipped unreadable saved connector credentials: ${it.safeLogType()}")
            }.getOrDefault(emptyMap())

            val transfer = secretStores.connectorTransfer(this)
            val mailCredentials = transfer.captureMail {
                appContext.getSharedPreferences(A2A_SECRETS_PREFS_NAME, Context.MODE_PRIVATE).all.keys
            }
            bundle = bundle.copy(
                apiConnectorCredentials = apiConnectorCredentials,
                connectorCredentials = connectorCredentials,
                mailCredentials = mailCredentials,
                cloudDriveCredentials = transfer.captureDrives(),
            ).withA2aSecrets(
                database = { A2ADatabase.get(appContext) },
                a2aStorage = secretStores.a2aSecretStore,
                loadInbound = { secretStores.a2aInboundConfigStore(appContext).loadToken() },
            )
        }

        if (BackupModuleId.NEXO_PLUGINS in selectedModules) {
            bundle = bundle.copy(plugin2Secrets = secretStores.plugin2SecretStore.snapshotForBackup())
        }
        return bundle
    }

    fun currentBackedUpDatabaseVersions(): Map<String, Int> =
        DatabaseRegistry.descriptors.filter { it.backedUp }.associate { it.fileName to it.version }
}
