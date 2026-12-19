package io.github.mangi.nexo.application.backup

import android.content.Context
import io.github.mangi.nexo.agent.auth.EncryptedProviderCredentialStorage
import io.github.mangi.nexo.agent.auth.ProviderCredential
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.CloudDriveProvider
import io.github.mangi.nexo.agent.connector.ConnectorConfigStore
import io.github.mangi.nexo.agent.connector.ConnectorCredentialAliases
import io.github.mangi.nexo.agent.connector.MailDirectory
import io.github.mangi.nexo.agent.mcp.McpOAuthBinding
import io.github.mangi.nexo.agent.mcp.McpOAuthCredentialStore
import io.github.mangi.nexo.agent.mcp.McpOAuthProvider
import io.github.mangi.nexo.agent.mcp.mcpOAuthHttpsUrl
import io.github.mangi.nexo.agent.mcp.mcpOAuthResource
import io.github.mangi.nexo.agent.mcp.mcpStdioCredentialBinding
import io.github.mangi.nexo.agent.mcp.validateMcpProtectedEndpoint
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
import io.github.mangi.nexo.data.model.ProviderAuthModes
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
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import kotlinx.coroutines.CancellationException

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
    fun connectorConfigStore(context: Context): ConnectorConfigStore =
        ConnectorConfigStore(context.applicationContext, a2aSecretStore)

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

    fun dumpSharedPreferences(
        context: Context,
        name: String,
        scrubRuntimeApiKey: Boolean = false,
    ): LogicalPrefsSnapshot = LogicalPreferences.dumpSharedPreferences(
        context,
        name,
        Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON.takeIf { scrubRuntimeApiKey },
    )

    suspend fun captureModelSettings(providerIds: List<String>): ModelSettingsLogicalSnapshot {
        val settings = SettingsDataStore.settings()
        val byProvider = linkedMapOf<String, String>()
        providerIds.forEach { id ->
            SettingsDataStore.selectedModelIdForProvider(id)?.takeIf(String::isNotBlank)?.let { byProvider[id] = it }
        }
        return ModelSettingsLogicalSnapshot(
            selectedProviderId = settings.selectedProviderId,
            selectedModelId = settings.selectedModelId,
            officialModelCatalogRevision = SettingsDataStore.officialModelCatalogRevision(),
            modelRoleSettings = SettingsDataStore.modelRoleSettings(),
            modelCandidateSettings = SettingsDataStore.modelCandidateSettings(),
            modelFallbackSettings = SettingsDataStore.modelFallbackSettings(),
            automationModelSettings = SettingsDataStore.automationModelSettings(),
            selectedModelByProvider = byProvider,
        )
    }

    suspend fun captureAppSettings(): AppSettingsLogicalSnapshot {
        val settings = SettingsDataStore.settings()
        val linuxDist = SettingsDataStore.linuxDistributionFlow().first()
        val linuxBackends = buildMap {
            listOfNotNull(linuxDist, "ubuntu").distinct().forEach { dist ->
                SettingsDataStore.linuxBackendFlow(dist).first()?.let { put(dist, it) }
            }
        }
        return AppSettingsLogicalSnapshot(
            appearance = settings.appearance,
            memoryEnabled = settings.memoryEnabled,
            speechSettings = SettingsDataStore.speechSettings(),
            webToolsSettings = SettingsDataStore.webToolsSettings(),
            cloudToolsSettings = SettingsDataStore.cloudToolsSettings(),
            subagentSettings = SettingsDataStore.subagentSettings(),
            agentPermissionMode = SettingsDataStore.agentPermissionMode(),
            linuxDistribution = linuxDist,
            linuxBackends = linuxBackends,
        )
    }

    suspend fun applyModelSettings(snapshot: ModelSettingsLogicalSnapshot) {
        snapshot.selectedModelByProvider.forEach { (pid, mid) ->
            SettingsDataStore.setSelection(pid, mid)
        }
        SettingsDataStore.setSelection(snapshot.selectedProviderId, snapshot.selectedModelId)
        SettingsDataStore.setOfficialModelCatalogRevision(snapshot.officialModelCatalogRevision)
        SettingsDataStore.setModelRoleSettings(snapshot.modelRoleSettings.normalized())
        SettingsDataStore.setModelCandidateSettings(snapshot.modelCandidateSettings.normalized())
        SettingsDataStore.setModelFallbackSettings(snapshot.modelFallbackSettings.normalized())
        SettingsDataStore.setAutomationModelSettings(snapshot.automationModelSettings)
    }

    suspend fun applyAppSettings(snapshot: AppSettingsLogicalSnapshot) {
        SettingsDataStore.updateSettings { current ->
            current.copy(
                memoryEnabled = snapshot.memoryEnabled,
                appearance = snapshot.appearance.normalized(),
            )
        }
        SettingsDataStore.setSpeechSettings(snapshot.speechSettings)
        SettingsDataStore.setWebToolsSettings(snapshot.webToolsSettings)
        SettingsDataStore.setCloudToolsSettings(snapshot.cloudToolsSettings)
        SettingsDataStore.setSubagentSettings(snapshot.subagentSettings)
        SettingsDataStore.setAgentPermissionMode(snapshot.agentPermissionMode)
        SettingsDataStore.setLinuxDistribution(snapshot.linuxDistribution)
        snapshot.linuxBackends.forEach { (dist, backend) ->
            SettingsDataStore.setLinuxBackend(dist, backend)
        }
    }

    suspend fun capturePortableSecrets(
        context: Context,
        selectedModules: Set<BackupModuleId>,
        providerKeyCipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context),
        secretStores: BackupSecretStores = BackupSecretStores.default(context, providerKeyCipher),
    ): PortableSecretsBundle {
        val appContext = context.applicationContext
        val effectiveCipher = secretStores.providerKeyCipher
        val providerApiKeys = linkedMapOf<String, String>()
        val providerCredentials = linkedMapOf<String, ProviderCredential>()
        var speechCredentials: io.github.mangi.nexo.data.model.SpeechCredentials? = null
        var cloudToolsCredentials: io.github.mangi.nexo.data.model.CloudToolsCredentials? = null
        val mcpBearerTokens = linkedMapOf<String, String>()
        val mcpProtectedCredentials = linkedMapOf<String, PortableMcpProtectedCredential>()
        val mcpOAuthCredentials = linkedMapOf<String, PortableMcpOAuthCredential>()
        val mcpOAuthCustodianSecrets = linkedMapOf<String, String>()
        var apiConnectorCredentials: Map<String, String> = emptyMap()
        var connectorCredentials: Map<String, String> = emptyMap()
        val mailCredentials = linkedMapOf<String, String>()
        val cloudDriveCredentials = linkedMapOf<String, String>()
        val a2aBearerTokens = linkedMapOf<String, String>()
        var a2aInboundToken: String? = null
        val plugin2Secrets = linkedMapOf<String, String>()

        if (BackupModuleId.MODELS_AND_CREDENTIALS in selectedModules) {
            val providerStorage = EncryptedProviderCredentialStorage(appContext)
            NexoCoreDatabase.get(appContext).providerDao().providers().forEach { record ->
                val providerId = record.provider.id
                if (record.provider.authMode == ProviderAuthModes.API_KEY &&
                    record.provider.apiKeyCiphertext.isNotEmpty()
                ) {
                    providerApiKeys[providerId] = effectiveCipher.decrypt(providerId, record.provider.apiKeyCiphertext)
                }
                captureOptional { providerStorage.read(providerId) }
                    .onSuccess { cred -> if (cred != null) providerCredentials[providerId] = cred }
                    .onFailure { AndroidAgentLogger.warn("Skipped unreadable provider credential: ${it.safeLogType()}") }
            }
            speechCredentials = captureOptional { SpeechSettingsRepository.credentials(appContext) }
                .getOrNull()
                ?.takeIf { PortableSecretsBundle(speechCredentials = it).hasCredentials() }
            cloudToolsCredentials = captureOptional { CloudToolsSettingsRepository.credentials(appContext) }
                .getOrNull()
                ?.takeIf { PortableSecretsBundle(cloudToolsCredentials = it).hasCredentials() }
        }

        if (BackupModuleId.SKILLS_AND_MCP in selectedModules) {
            val mcpStorage = secretStores.mcpSecretStore
            val oauthStore = secretStores.mcpOAuthStore
            val a2aStorage = secretStores.a2aSecretStore
            captureOptional {
                NexoCoreDatabase.get(appContext).mcpServerDao().servers().map { it.toDomain() }
            }.getOrDefault(emptyList()).forEach { server ->
                captureOptional { mcpStorage.bearerToken(server.id) }
                    .getOrNull()
                    ?.takeIf(String::isNotBlank)
                    ?.let { mcpBearerTokens[server.id] = it }
                captureMcpProtectedCredential(server, mcpStorage)?.let {
                    mcpProtectedCredentials[server.id] = it
                }
                captureMcpOAuthCredential(server, mcpStorage, oauthStore)?.let {
                    mcpOAuthCredentials[server.id] = it
                }
            }
            captureMcpOAuthCustodianSecrets(appContext, mcpStorage, mcpOAuthCustodianSecrets)

            apiConnectorCredentials = captureOptional {
                ApiConnectorCredentialTransfer.capture(appContext, mcpStorage).credentials
            }.getOrDefault(emptyMap())
            connectorCredentials = captureOptional {
                secretStores.connectorConfigStore(appContext).exportCredentials()
            }.onFailure {
                AndroidAgentLogger.warn("Skipped unreadable saved connector credentials: ${it.safeLogType()}")
            }.getOrDefault(emptyMap())

            captureMailCredentials(appContext, a2aStorage, mailCredentials)
            captureCloudDriveCredentials(a2aStorage, cloudDriveCredentials)

            captureOptional {
                val a2aSqlite = A2ADatabase.get(appContext).openHelper.readableDatabase
                captureOptional { a2aSqlite.query("PRAGMA busy_timeout = 5000").use { it.moveToFirst() } }
                a2aSqlite.query(
                    "SELECT authSecretAlias FROM a2a_agents WHERE authSecretAlias IS NOT NULL",
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val alias = cursor.getString(0) ?: continue
                        captureOptional { a2aStorage.load(alias) }
                            .getOrNull()
                            ?.takeIf(String::isNotBlank)
                            ?.let { a2aBearerTokens[alias] = it }
                    }
                }
            }
            a2aInboundToken = captureOptional { secretStores.a2aInboundConfigStore(appContext).loadToken() }
                .getOrNull()
                ?.takeIf(String::isNotBlank)
        }

        if (BackupModuleId.NEXO_PLUGINS in selectedModules) {
            plugin2Secrets.putAll(secretStores.plugin2SecretStore.snapshotForBackup())
        }

        return PortableSecretsBundle(
            selectedModules = selectedModules.map { it.wireId }.sorted(),
            providerApiKeys = providerApiKeys,
            providerCredentials = providerCredentials,
            mcpBearerTokens = mcpBearerTokens,
            mcpProtectedCredentials = mcpProtectedCredentials,
            mcpOAuthCredentials = mcpOAuthCredentials,
            mcpOAuthCustodianSecrets = mcpOAuthCustodianSecrets,
            apiConnectorCredentials = apiConnectorCredentials,
            connectorCredentials = connectorCredentials,
            mailCredentials = mailCredentials,
            cloudDriveCredentials = cloudDriveCredentials,
            a2aBearerTokens = a2aBearerTokens,
            a2aInboundToken = a2aInboundToken,
            speechCredentials = speechCredentials,
            cloudToolsCredentials = cloudToolsCredentials,
            plugin2Secrets = plugin2Secrets,
        )
    }

    private fun captureMcpProtectedCredential(
        server: McpServerSetting,
        mcpStorage: McpSecretStore,
    ): PortableMcpProtectedCredential? {
        if (!McpAuthorizationType.isBoundCredential(server.authorizationType)) return null
        return captureOptional {
            val endpoint = if (server.authorizationType == McpAuthorizationType.STDIO_ENV) {
                mcpStdioCredentialBinding(server)
            } else {
                validateMcpProtectedEndpoint(server).toString()
            }
            when (val cred = mcpStorage.protectedCredential(server.id, server.authorizationType, endpoint)) {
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
                null -> null
            }
        }.onFailure {
            AndroidAgentLogger.warn("Skipped unreadable MCP protected credential: ${it.safeLogType()}")
        }.getOrNull()
    }

    private fun captureMcpOAuthCredential(
        server: McpServerSetting,
        mcpStorage: McpSecretStore,
        oauthStore: McpOAuthCredentialStore,
    ): PortableMcpOAuthCredential? {
        if (server.authorizationType != McpAuthorizationType.OAUTH) return null
        return captureOptional {
            val resource = mcpOAuthResource(server.url)
            val bindingJson = mcpStorage.oauthBinding(server.id, server.createdAt, resource) ?: return@captureOptional null
            val body = JSONObject(bindingJson)
            val issuer = body.getString("issuer")
            val clientId = body.getString("clientId")
            val redirectUri = body.getString("redirectUri")
            val authorizationEndpoint = body.getString("authorizationEndpoint")
            val tokenEndpoint = body.getString("tokenEndpoint")
            val provider = McpOAuthProvider(
                binding = McpOAuthBinding(
                    resource = resource,
                    issuer = issuer,
                    clientId = clientId,
                    redirectUri = redirectUri,
                    tokenEndpoint = mcpOAuthHttpsUrl(tokenEndpoint),
                ),
                authorizationEndpoint = mcpOAuthHttpsUrl(authorizationEndpoint),
                defaultScopes = emptyList(),
                requiresIssuerInCallback = false,
            )
            val credential = oauthStore.load(server.id, provider) ?: return@captureOptional null
            PortableMcpOAuthCredential(
                serverId = server.id,
                createdAt = server.createdAt,
                resource = resource,
                issuer = issuer,
                clientId = clientId,
                redirectUri = redirectUri,
                authorizationEndpoint = authorizationEndpoint,
                tokenEndpoint = tokenEndpoint,
                accessToken = credential.accessToken,
                refreshToken = credential.refreshToken,
                expiresAtMillis = credential.expiresAtMillis,
                scopes = credential.scopes,
            )
        }.onFailure {
            AndroidAgentLogger.warn("Skipped unreadable MCP OAuth credential: ${it.safeLogType()}")
        }.getOrNull()
    }

    private fun captureMcpOAuthCustodianSecrets(
        context: Context,
        mcpStorage: McpSecretStore,
        out: MutableMap<String, String>,
    ) {
        val prefs = context.getSharedPreferences(McpSecretStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        prefs.all.keys.sorted().forEach { prefKey ->
            if (!prefKey.startsWith(BEARER_OAUTH_CUSTODIAN_PREF_PREFIX)) return@forEach
            val serverId = prefKey.removePrefix(BEARER_OAUTH_CUSTODIAN_PREF_PREFIX)
            if (serverId.isBlank()) return@forEach
            captureOptional { mcpStorage.bearerToken("$OAUTH_CUSTODIAN_KEY_PREFIX$serverId") }
                .getOrNull()
                ?.takeIf(String::isNotBlank)
                ?.let { out[serverId] = it }
        }
    }

    private fun captureMailCredentials(
        context: Context,
        a2aStorage: A2ASecretStore,
        out: MutableMap<String, String>,
    ) {
        MailDirectory.providers.forEach { preset ->
            captureOptional { ConnectorCredentialAliases.mail(preset).load(a2aStorage) }
                .onFailure { AndroidAgentLogger.warn("Skipped unreadable mail credential: ${it.safeLogType()}") }
                .getOrNull()
                ?.takeIf(String::isNotBlank)
                ?.let { out[preset.id] = it }
        }
        val a2aPrefs = context.getSharedPreferences(A2A_SECRETS_PREFS_NAME, Context.MODE_PRIVATE)
        a2aPrefs.all.keys.sorted().forEach { key ->
            val presetId = when {
                key.startsWith("nexo-mail.") -> key.removePrefix("nexo-mail.")
                key.startsWith("eta-mail.") -> key.removePrefix("eta-mail.")
                else -> null
            } ?: return@forEach
            if (presetId in out || !MAIL_PRESET_ID_PATTERN.matches(presetId)) return@forEach
            captureOptional { a2aStorage.load("nexo-mail.$presetId") ?: a2aStorage.load("eta-mail.$presetId") }
                .onFailure { AndroidAgentLogger.warn("Skipped unreadable custom mail credential: ${it.safeLogType()}") }
                .getOrNull()
                ?.takeIf(String::isNotBlank)
                ?.let { out[presetId] = it }
        }
    }

    private fun captureCloudDriveCredentials(
        a2aStorage: A2ASecretStore,
        out: MutableMap<String, String>,
    ) {
        CloudDriveProvider.entries.forEach { provider ->
            val code = CloudDriveCapabilityBusAdapter.providerCode(provider)
            captureOptional { ConnectorCredentialAliases.drive(provider).load(a2aStorage) }
                .onFailure { AndroidAgentLogger.warn("Skipped unreadable cloud drive credential: ${it.safeLogType()}") }
                .getOrNull()
                ?.takeIf(String::isNotBlank)
                ?.let { out[code] = it }
        }
    }

    fun hasCachedRuntimeApiKey(context: Context): Boolean {
        val raw = context.applicationContext
            .getSharedPreferences(AGENT_PREFS_NAME, Context.MODE_PRIVATE)
            .getString(Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON, "")
            .orEmpty()
        if (raw.isBlank()) return false
        return captureOptional { JSONObject(raw).optString("apiKey").isNotBlank() }.getOrDefault(true)
    }

    fun currentBackedUpDatabaseVersions(): Map<String, Int> =
        DatabaseRegistry.descriptors.filter { it.backedUp }.associate { it.fileName to it.version }

    private inline fun <T> captureOptional(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }
}
