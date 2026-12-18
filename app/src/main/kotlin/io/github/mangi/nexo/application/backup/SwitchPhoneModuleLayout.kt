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
import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.data.repository.ProviderApiKeyCipher
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.fork.a2a.A2AInboundConfigStore
import io.github.mangi.nexo.fork.a2a.A2ASecretStore
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.MediaArtifactStore
import io.github.mangi.nexo.storage.NexoCoreDatabase
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.MigrationCategory
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.flow.first
import org.json.JSONObject

/**
 * Injectable credential store bundle for switch-phone backup capture and destination Keystore
 * re-encryption without modifying production Android Keystore aliases.
 */
internal class BackupSecretStores(
    val providerKeyCipher: ProviderApiKeyCipher,
    val mcpSecretStore: McpSecretStore,
    val mcpOAuthStore: McpOAuthCredentialStore,
    val a2aSecretStore: A2ASecretStore,
) {
    fun connectorConfigStore(context: Context): ConnectorConfigStore =
        ConnectorConfigStore(context.applicationContext, a2aSecretStore)

    fun a2aInboundConfigStore(context: Context): A2AInboundConfigStore =
        A2AInboundConfigStore(context.applicationContext, a2aSecretStore)

    companion object {
        fun default(
            context: Context,
            providerKeyCipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context),
        ): BackupSecretStores {
            val app = context.applicationContext
            return BackupSecretStores(
                providerKeyCipher = providerKeyCipher,
                mcpSecretStore = McpSecretStore(app),
                mcpOAuthStore = McpOAuthCredentialStore(app),
                a2aSecretStore = A2ASecretStore(app),
            )
        }
    }
}

/**
 * Single source of truth for per-module logical tables, resource roots, exclusion policies,
 * SettingsDataStore / SharedPreferences codecs, and portable credential capture.
 */
internal object SwitchPhoneModuleLayout {
    const val LOCAL_MODELS_DIR = "local_models"
    const val LOCAL_MODEL_INDEX_REL = "local_models/index-v1.json"
    const val PLUGIN2_PREFS_NAME = "nexo_plugin2_prefs"
    const val PLUGIN2_STATE_NAME = "nexo_plugin2_state"
    const val PLUGIN2_SECRETS_NAME = "nexo_plugin2_secrets"
    const val A2A_INBOUND_PREFS_NAME = "nexo_a2a_inbound"
    const val A2A_SECRETS_PREFS_NAME = "nexo_a2a_secrets"
    const val CONNECTOR_CONFIGS_PREFS_NAME = "nexo_connector_configs"
    const val AGENT_PREFS_NAME = "nexo_agent_preferences"
    const val PROACTIVE_GOVERNANCE_PREFS_NAME = "nexo_proactive_governance"
    const val EPISODIC_CAPSULE_PREFS_NAME = "nexo_episodic_capsule"
    const val MCP_OAUTH_DIR_NAME = "mcp-oauth-v1"
    const val OAUTH_CUSTODIAN_KEY_PREFIX = "oauth_custodian_"
    const val BEARER_OAUTH_CUSTODIAN_PREF_PREFIX = "bearer_oauth_custodian_"
    val EPHEMERAL_LEASE_TABLES: Set<String> = setOf("job_leases", "agent_task_leases")
    val MAIL_PRESET_ID_PATTERN: Regex = Regex("[a-z0-9][a-z0-9._-]{0,47}")

    private val DRIVE_PREFIX = Regex("^[A-Za-z]:")
    private val RAW_DB_SUFFIXES = listOf(".db", ".db-wal", ".db-shm", ".db-journal", "-wal", "-shm", "-journal")
    private val MODEL_WEIGHT_EXTENSIONS = setOf(
        "gguf", "litertlm", "task", "mnn", "onnx", "bin", "safetensors", "pt", "pth", "tflite", "part", "tmp",
    )

    fun coreTablesInInsertOrder(module: BackupModuleId, includeNotepad: Boolean = true): List<String> = when (module) {
        BackupModuleId.MODELS_AND_CREDENTIALS -> listOf("model_providers", "provider_models")
        BackupModuleId.CONVERSATIONS_AND_BRANCHES -> buildList {
            addAll(
                listOf(
                    "conversations",
                    "conversation_folders",
                    "projects",
                    "roleplay_characters",
                    "roleplay_user_persona",
                    "conversation_state",
                    "conversation_archive_settings",
                    "conversation_messages",
                    "conversation_context_checkpoints",
                    "conversation_branches",
                    "conversation_message_origins",
                    "conversation_branch_setups",
                    "conversation_extensions",
                    "conversation_archive_events",
                    "project_subject_bindings",
                    "branch_setup_receipts",
                ),
            )
            if (includeNotepad) {
                addAll(listOf("folders", "notebook_metadata", "notes", "versions"))
            }
            add("agent_text_chunks")
        }
        BackupModuleId.MEMORY_AND_PERSONA -> listOf(
            "memory_entries",
            "memory_entities",
            "memory_edges",
            "memory_embeddings",
            "memory_jobs",
            "memory_search_tokens",
            "memory_prompt_usage",
            "learning_candidates",
            "learning_evidence",
            "learning_rules",
            "learning_rule_versions",
            "learning_rule_changes",
            "learning_feedback",
        ) + SwitchPhoneKnowledge.tables
        BackupModuleId.SKILLS_AND_MCP -> listOf(
            "skill_registry",
            "skill_experiences",
            "skill_recipes",
            "skill_recipe_versions",
            "mcp_servers",
        )
        else -> emptyList()
    }

    fun automationTablesInInsertOrder(module: BackupModuleId): List<String> = when (module) {
        BackupModuleId.TASKS_AND_AUTOMATION -> listOf(
            "agent_task_definitions",
            "agent_task_schedules",
            "automation_triggers",
            "agent_task_runs",
            "agent_task_leases",
            "agent_task_events",
            "agent_task_attention",
            "meeting_rooms",
            "meeting_participants",
            "meeting_messages",
            "meeting_tasks",
            "meeting_events",
            "meeting_participant_contexts",
            "notification_history",
            "proactive_proposals",
            "job_records",
            "job_leases",
            "job_events",
        )
        else -> emptyList()
    }

    /** Logical SharedPreferences files owned by each switch-phone backup module. */
    fun sharedPreferencesNames(module: BackupModuleId): List<String> = when (module) {
        BackupModuleId.CONVERSATIONS_AND_BRANCHES -> listOf(draftPreferencesName())
        BackupModuleId.MEMORY_AND_PERSONA -> listOf(EPISODIC_CAPSULE_PREFS_NAME)
        BackupModuleId.NEXO_PLUGINS -> listOf(PLUGIN2_PREFS_NAME, PLUGIN2_STATE_NAME)
        BackupModuleId.TASKS_AND_AUTOMATION -> listOf(PROACTIVE_GOVERNANCE_PREFS_NAME)
        BackupModuleId.SKILLS_AND_MCP -> listOf(A2A_INBOUND_PREFS_NAME, CONNECTOR_CONFIGS_PREFS_NAME)
        BackupModuleId.APP_SETTINGS -> listOf(AGENT_PREFS_NAME)
        else -> emptyList()
    }

    /** Exported automation tables omit device-local execution leases so old leases never travel to a new phone. */
    fun automationTablesToExport(module: BackupModuleId): List<String> =
        automationTablesInInsertOrder(module).filterNot { it in EPHEMERAL_LEASE_TABLES }

    fun a2aTablesInInsertOrder(module: BackupModuleId): List<String> = when (module) {
        BackupModuleId.SKILLS_AND_MCP -> listOf(
            "a2a_agents",
            "a2a_tasks",
            "a2a_events",
            "a2a_artifacts",
            "a2a_inbound_tasks",
            "a2a_inbound_continuations",
            "a2a_inbound_artifacts",
            "a2a_inbound_approvals",
        )
        else -> emptyList()
    }

    /** Relative paths under `context.filesDir` owned by each module (excluding raw DBs, rootfs & weights). */
    fun resourceRoots(filesDir: File, module: BackupModuleId, includeNotepad: Boolean = true): List<String> = when (module) {
        BackupModuleId.MODELS_AND_CREDENTIALS -> listOf(LOCAL_MODEL_INDEX_REL)
        BackupModuleId.CONVERSATIONS_AND_BRANCHES -> buildList {
            add(MediaArtifactStore.MEDIA_DIR_NAME)
            add("conversation_attachment_images")
            add("conversation_attachment_drafts")
            add("roleplay")
            if (includeNotepad) add("independent-notepad")
        }
        BackupModuleId.MEMORY_AND_PERSONA -> listOf("memory", "learning")
        BackupModuleId.NEXO_PLUGINS -> listOf(
            "plugin2/registry.json",
            "plugin2/installed",
            "plugin2/dev",
            "plugin2/snapshots",
            "plugin2/data",
        )
        BackupModuleId.TASKS_AND_AUTOMATION -> buildList {
            add("automation-inputs")
            add("workflow-state/automation-results")
            val meetingDirs = filesDir.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("meeting") }
                ?.map { it.name }
                ?.sorted()
                .orEmpty()
            addAll(meetingDirs.ifEmpty { listOf("meeting-artifacts") })
        }.distinct()
        BackupModuleId.SKILLS_AND_MCP -> listOf("skills", "capability-center")
        BackupModuleId.APP_SETTINGS -> listOf("linux-environment", "nexo_app_control", "workflow-state")
        BackupModuleId.WORKSPACE_FILES -> listOf(
            workspaceRelativePath(filesDir),
            "workspace-artifacts.json",
        )
    }

    fun workspaceRelativePath(filesDir: File): String {
        val workspace = TerminalPrivateStorage.workspace(filesDir)
        return runCatching { workspace.relativeTo(filesDir).invariantSeparatorsPath }
            .getOrDefault("terminal-user/workspace")
    }

    fun isForbiddenArchivePath(path: String): Boolean {
        val lower = path.lowercase()
        if (RAW_DB_SUFFIXES.any { lower.endsWith(it) }) return true
        if ("/proot/" in lower || lower.startsWith("proot/") || "/rootfs/" in lower) return true
        if (lower.contains("terminal/proot") || lower.contains("terminal-user/proot")) return true
        if (lower.contains("local_models/models/") ||
            lower.contains("local_models/downloads/") ||
            lower.contains("local_models/litert-cache/") ||
            lower.contains("local_models/mnn-cache/")
        ) return true
        if (lower.contains(Plugin2Store.APPROVALS_DIRECTORY.lowercase())) return true
        if (lower.contains("androidx.work.workdb") || lower.contains("nexo_auto_backup_secret")) return true
        if (lower.contains("eta-portable-secrets") || lower.contains("nexo-portable-secrets")) return true
        if (lower.contains("mcp-oauth-v1") || lower.contains("nexo_mcp_protected_secrets")) return true
        return false
    }

    fun isExcludedResourceRelativePath(module: BackupModuleId, relativeToFilesDir: String): Boolean {
        val normalized = relativeToFilesDir.replace('\\', '/').trimStart('/')
        if (isForbiddenArchivePath(normalized)) return true
        if (module == BackupModuleId.APP_SETTINGS &&
            (normalized == "workflow-state/automation-results" ||
                normalized.startsWith("workflow-state/automation-results/"))
        ) {
            return true
        }
        if (module == BackupModuleId.MODELS_AND_CREDENTIALS && normalized != LOCAL_MODEL_INDEX_REL) {
            return true
        }
        if (module == BackupModuleId.NEXO_PLUGINS && normalized.startsWith("plugin2/tmp_")) {
            return true
        }
        return false
    }

    fun isLocalModelWeightFile(relativeToLocalModelsDir: String): Boolean {
        val lower = relativeToLocalModelsDir.replace('\\', '/').lowercase()
        if (lower == "index-v1.json") return false
        if (lower.startsWith("models/") || lower.startsWith("downloads/") ||
            lower.startsWith("litert-cache/") || lower.startsWith("mnn-cache/")
        ) return true
        val ext = lower.substringAfterLast('.', "")
        return ext in MODEL_WEIGHT_EXTENSIONS
    }

    fun migrationCategoryFor(module: BackupModuleId, entryPath: String, encrypted: Boolean): MigrationCategory = when {
        entryPath == SWITCH_SECRETS_ENTRY -> if (encrypted) MigrationCategory.CREDENTIALS else MigrationCategory.SETTINGS
        module == BackupModuleId.MODELS_AND_CREDENTIALS -> MigrationCategory.MODELS
        module == BackupModuleId.CONVERSATIONS_AND_BRANCHES -> MigrationCategory.CONVERSATIONS
        module == BackupModuleId.MEMORY_AND_PERSONA -> MigrationCategory.MEMORY
        module == BackupModuleId.NEXO_PLUGINS -> MigrationCategory.WORKSPACE_FILES
        module == BackupModuleId.TASKS_AND_AUTOMATION -> MigrationCategory.TASKS
        module == BackupModuleId.SKILLS_AND_MCP -> MigrationCategory.SKILLS
        module == BackupModuleId.APP_SETTINGS -> MigrationCategory.SETTINGS
        module == BackupModuleId.WORKSPACE_FILES -> MigrationCategory.WORKSPACE_FILES
        else -> MigrationCategory.SETTINGS
    }

    fun modulePayloadEntry(module: BackupModuleId): String = "modules/${module.wireId}.json"

    fun resourceEntryPrefix(module: BackupModuleId): String = "resources/${module.wireId}/"

    fun normalizeArchiveEntry(raw: String): String {
        if (raw.isBlank() || raw.startsWith('/') || '\\' in raw || '\u0000' in raw ||
            DRIVE_PREFIX.containsMatchIn(raw) || raw.split('/').any { it.isEmpty() || it == "." || it == ".." }
        ) {
            throw NexoBackupException("备份条目路径无效")
        }
        return raw
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun moduleSha256(entries: List<SwitchPhoneEntryManifest>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        entries.sortedBy { it.path }.forEach { entry ->
            digest.update(entry.path.toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(entry.sha256.toByteArray(Charsets.US_ASCII))
            digest.update('\n'.code.toByte())
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun dumpSharedPreferences(
        context: Context,
        name: String,
        scrubRuntimeApiKey: Boolean = false,
    ): LogicalPrefsSnapshot {
        val prefs = context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)
        val out = linkedMapOf<String, LogicalPrefValue>()
        prefs.all.toSortedMap().forEach { (key, value) ->
            val converted = when (value) {
                is String -> {
                    val sanitized = if (scrubRuntimeApiKey && key == Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON) {
                        scrubApiKeyFromJson(value)
                    } else value
                    LogicalPrefValue("string", stringValue = sanitized)
                }
                is Boolean -> LogicalPrefValue("boolean", booleanValue = value)
                is Int -> LogicalPrefValue("int", intValue = value)
                is Long -> LogicalPrefValue("long", longValue = value)
                is Float -> LogicalPrefValue("float", floatValue = value)
                is Set<*> -> LogicalPrefValue(
                    "string_set",
                    stringSetValue = value.filterIsInstance<String>().sorted(),
                )
                else -> null
            }
            if (converted != null) out[key] = converted
        }
        return LogicalPrefsSnapshot(name = name, entries = out)
    }

    fun restoreSharedPreferences(context: Context, snapshot: LogicalPrefsSnapshot) {
        val prefs = context.applicationContext.getSharedPreferences(snapshot.name, Context.MODE_PRIVATE)
        val editor = prefs.edit().clear()
        snapshot.entries.forEach { (key, value) ->
            when (value.type) {
                "string" -> editor.putString(key, value.stringValue.orEmpty())
                "boolean" -> editor.putBoolean(key, value.booleanValue ?: false)
                "int" -> editor.putInt(key, value.intValue ?: 0)
                "long" -> editor.putLong(key, value.longValue ?: 0L)
                "float" -> editor.putFloat(key, value.floatValue ?: 0f)
                "string_set" -> editor.putStringSet(key, value.stringSetValue.orEmpty().toSet())
            }
        }
        check(editor.commit()) { "无法写入偏好设置：${snapshot.name}" }
    }

    suspend fun captureModelSettings(providerIds: List<String>): ModelSettingsLogicalSnapshot? = runCatching {
        val settings = SettingsDataStore.settings()
        val byProvider = linkedMapOf<String, String>()
        providerIds.forEach { id ->
            SettingsDataStore.selectedModelIdForProvider(id)?.takeIf(String::isNotBlank)?.let { byProvider[id] = it }
        }
        ModelSettingsLogicalSnapshot(
            selectedProviderId = settings.selectedProviderId,
            selectedModelId = settings.selectedModelId,
            officialModelCatalogRevision = SettingsDataStore.officialModelCatalogRevision(),
            modelRoleSettings = SettingsDataStore.modelRoleSettings(),
            modelCandidateSettings = SettingsDataStore.modelCandidateSettings(),
            modelFallbackSettings = SettingsDataStore.modelFallbackSettings(),
            automationModelSettings = SettingsDataStore.automationModelSettings(),
            selectedModelByProvider = byProvider,
        )
    }.getOrNull()

    suspend fun captureAppSettings(): AppSettingsLogicalSnapshot? = runCatching {
        val settings = SettingsDataStore.settings()
        val linuxDist = SettingsDataStore.linuxDistributionFlow().first()
        val linuxBackends = buildMap {
            listOfNotNull(linuxDist, "ubuntu").distinct().forEach { dist ->
                SettingsDataStore.linuxBackendFlow(dist).first()?.let { put(dist, it) }
            }
        }
        AppSettingsLogicalSnapshot(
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
    }.getOrNull()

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
                runCatching { providerStorage.read(providerId) }
                    .onSuccess { cred -> if (cred != null) providerCredentials[providerId] = cred }
                    .onFailure { AndroidAgentLogger.warn("Skipped unreadable provider credential: ${it.safeLogType()}") }
            }
            speechCredentials = runCatching { SpeechSettingsRepository.credentials(appContext) }
                .getOrNull()
                ?.takeIf { PortableSecretsBundle(speechCredentials = it).hasCredentials() }
            cloudToolsCredentials = runCatching { CloudToolsSettingsRepository.credentials(appContext) }
                .getOrNull()
                ?.takeIf { PortableSecretsBundle(cloudToolsCredentials = it).hasCredentials() }
        }

        if (BackupModuleId.SKILLS_AND_MCP in selectedModules) {
            val mcpStorage = secretStores.mcpSecretStore
            val oauthStore = secretStores.mcpOAuthStore
            val a2aStorage = secretStores.a2aSecretStore
            runCatching {
                NexoCoreDatabase.get(appContext).mcpServerDao().servers().map { it.toDomain() }
            }.getOrDefault(emptyList()).forEach { server ->
                runCatching { mcpStorage.bearerToken(server.id) }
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

            apiConnectorCredentials = runCatching {
                ApiConnectorCredentialTransfer.capture(appContext, mcpStorage).credentials
            }.getOrDefault(emptyMap())
            connectorCredentials = runCatching {
                secretStores.connectorConfigStore(appContext).exportCredentials()
            }.onFailure {
                AndroidAgentLogger.warn("Skipped unreadable saved connector credentials: ${it.safeLogType()}")
            }.getOrDefault(emptyMap())

            captureMailCredentials(appContext, a2aStorage, mailCredentials)
            captureCloudDriveCredentials(a2aStorage, cloudDriveCredentials)

            runCatching {
                val a2aSqlite = A2ADatabase.get(appContext).openHelper.readableDatabase
                runCatching { a2aSqlite.query("PRAGMA busy_timeout = 5000").use { it.moveToFirst() } }
                a2aSqlite.query(
                    "SELECT authSecretAlias FROM a2a_agents WHERE authSecretAlias IS NOT NULL",
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val alias = cursor.getString(0) ?: continue
                        runCatching { a2aStorage.load(alias) }
                            .getOrNull()
                            ?.takeIf(String::isNotBlank)
                            ?.let { a2aBearerTokens[alias] = it }
                    }
                }
            }
            a2aInboundToken = runCatching { secretStores.a2aInboundConfigStore(appContext).loadToken() }
                .getOrNull()
                ?.takeIf(String::isNotBlank)
        }

        if (BackupModuleId.NEXO_PLUGINS in selectedModules) {
            val secretPrefs = appContext.getSharedPreferences(PLUGIN2_SECRETS_NAME, Context.MODE_PRIVATE)
            val store = Plugin2SecretStore(appContext)
            secretPrefs.all.keys.sorted().forEach { fullKey ->
                val sep = fullKey.indexOf("::")
                if (sep > 0 && sep + 2 < fullKey.length) {
                    val plain = runCatching {
                        store.get(fullKey.substring(0, sep), fullKey.substring(sep + 2))
                    }.getOrDefault("")
                    if (plain.isNotEmpty()) plugin2Secrets[fullKey] = plain
                }
            }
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
        return runCatching {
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
        return runCatching {
            val resource = mcpOAuthResource(server.url)
            val bindingJson = mcpStorage.oauthBinding(server.id, server.createdAt, resource) ?: return@runCatching null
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
            val credential = oauthStore.load(server.id, provider) ?: return@runCatching null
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
            runCatching { mcpStorage.bearerToken("$OAUTH_CUSTODIAN_KEY_PREFIX$serverId") }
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
            runCatching { ConnectorCredentialAliases.mail(preset).load(a2aStorage) }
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
            runCatching { a2aStorage.load("nexo-mail.$presetId") ?: a2aStorage.load("eta-mail.$presetId") }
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
            runCatching { ConnectorCredentialAliases.drive(provider).load(a2aStorage) }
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
        return runCatching { JSONObject(raw).optString("apiKey").isNotBlank() }.getOrDefault(true)
    }

    fun currentBackedUpDatabaseVersions(): Map<String, Int> =
        DatabaseRegistry.descriptors.filter { it.backedUp }.associate { it.fileName to it.version }

    fun draftPreferencesName(): String = ConversationDraftRepository.PREFERENCES_NAME

    private fun scrubApiKeyFromJson(raw: String): String {
        if (raw.isBlank()) return raw
        return runCatching {
            val obj = JSONObject(raw)
            if (obj.has("apiKey")) obj.put("apiKey", "")
            obj.toString()
        }.getOrDefault("")
    }
}
