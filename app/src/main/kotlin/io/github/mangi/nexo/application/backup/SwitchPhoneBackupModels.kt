package io.github.mangi.nexo.application.backup

import io.github.mangi.nexo.agent.approval.ApprovalPreferenceBackup
import io.github.mangi.nexo.agent.auth.ProviderCredential
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.model.AutomationModelSettings
import io.github.mangi.nexo.data.model.CloudToolsCredentials
import io.github.mangi.nexo.data.model.CloudToolsSettings
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ModelFallbackSettings
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.SubagentSettings
import io.github.mangi.nexo.data.model.WebToolsSettings
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import kotlinx.serialization.Serializable

internal const val SWITCH_BACKUP_FORMAT: String = "nexo-switch-backup"
// v1 did not carry knowledge tables or browser bookmarks. Older readers must not
// report successful recovery of a v2 archive while silently dropping these fields.
internal const val SWITCH_BACKUP_SCHEMA_VERSION: Int = 2
internal const val SWITCH_MANIFEST_ENTRY: String = "manifest.json"
internal const val SWITCH_SECRETS_ENTRY: String = "modules/secrets.json"

internal val SWITCH_EXCLUDED_POLICIES: List<String> = listOf(
    "raw_sqlite_databases",
    "linux_rootfs",
    "local_model_weights",
    "runtime_and_metrics_dbs",
    "device_local_approvals",
)

@Serializable
internal data class SwitchPhoneBackupManifest(
    val format: String = SWITCH_BACKUP_FORMAT,
    val schemaVersion: Int = SWITCH_BACKUP_SCHEMA_VERSION,
    val exportedAt: Long,
    val appVersion: String,
    val sourceApplicationId: String,
    val migrationSchemaVersion: Int,
    val encrypted: Boolean,
    val selectedModules: List<String>,
    val includeNotepad: Boolean = true,
    val excludedPolicies: List<String> = SWITCH_EXCLUDED_POLICIES,
    val excludedLinuxBytes: Long = 0L,
    val excludedLocalModelBytes: Long = 0L,
    val databaseVersions: Map<String, Int> = emptyMap(),
    val moduleSummaries: List<SwitchPhoneModuleManifest> = emptyList(),
    val entries: List<SwitchPhoneEntryManifest> = emptyList(),
    val totalEntries: Int = 0,
    val totalBytes: Long = 0L,
    val providerCount: Int = 0,
    val modelCount: Int = 0,
    val conversationCount: Int = 0,
    val messageCount: Int = 0,
    val memoryBytes: Int = 0,
    val characterCount: Int = 0,
) {
    fun resolvedModules(): Set<BackupModuleId> =
        selectedModules.mapNotNull(BackupModuleId::fromWireId).toSet()
}

@Serializable
internal data class SwitchPhoneModuleManifest(
    val moduleId: String,
    val itemCount: Int = 0,
    val bytes: Long = 0L,
    val entryCount: Int = 0,
    val hasSecrets: Boolean = false,
    val sha256: String,
)

@Serializable
internal data class SwitchPhoneEntryManifest(
    val path: String,
    val moduleId: String,
    val size: Long,
    val sha256: String,
    val category: String,
    val mode: Int? = null,
)

@Serializable
internal data class LogicalPrefValue(
    val type: String,
    val stringValue: String? = null,
    val booleanValue: Boolean? = null,
    val intValue: Int? = null,
    val longValue: Long? = null,
    val floatValue: Float? = null,
    val stringSetValue: List<String>? = null,
)

@Serializable
internal data class LogicalPrefsSnapshot(
    val name: String,
    val entries: Map<String, LogicalPrefValue> = emptyMap(),
)

@Serializable
internal data class ModelSettingsLogicalSnapshot(
    val selectedProviderId: String? = null,
    val selectedModelId: String? = null,
    val officialModelCatalogRevision: Int = 0,
    val modelRoleSettings: ModelRoleSettings = ModelRoleSettings(),
    val modelCandidateSettings: ModelCandidateSettings = ModelCandidateSettings(),
    val modelFallbackSettings: ModelFallbackSettings = ModelFallbackSettings(),
    val automationModelSettings: AutomationModelSettings = AutomationModelSettings(),
    val selectedModelByProvider: Map<String, String> = emptyMap(),
)

@Serializable
internal data class AppSettingsLogicalSnapshot(
    val appearance: AppearanceSettings = AppearanceSettings(),
    val memoryEnabled: Boolean = true,
    val speechSettings: SpeechSettings = SpeechSettings(),
    val webToolsSettings: WebToolsSettings = WebToolsSettings(),
    val cloudToolsSettings: CloudToolsSettings = CloudToolsSettings(),
    val subagentSettings: SubagentSettings = SubagentSettings(),
    val agentPermissionMode: AgentPermissionMode = AgentPermissionMode.SMART_APPROVAL,
    val linuxDistribution: String? = null,
    val linuxBackends: Map<String, String> = emptyMap(),
)

@Serializable
internal data class PendingStartupSettingsRestore(
    val modelSettings: ModelSettingsLogicalSnapshot? = null,
    val appSettings: AppSettingsLogicalSnapshot? = null,
)

@Serializable
internal data class SwitchPhoneModulePayload(
    val moduleId: String,
    val tables: List<LogicalTableSnapshot> = emptyList(),
    val prefs: List<LogicalPrefsSnapshot> = emptyList(),
    val modelSettings: ModelSettingsLogicalSnapshot? = null,
    val appSettings: AppSettingsLogicalSnapshot? = null,
    val approvalEvidence: ApprovalPreferenceBackup? = null,
    val miniAppDatabases: List<MiniAppLogicalDatabase> = emptyList(),
    val resourceRoots: List<String> = emptyList(),
    val browserBookmarks: BrowserBookmarkSnapshot? = null,
)

@Serializable
internal data class PortableMcpOAuthCredential(
    val serverId: String,
    val createdAt: Long,
    val resource: String,
    val issuer: String,
    val clientId: String,
    val redirectUri: String,
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresAtMillis: Long? = null,
    val scopes: List<String> = emptyList(),
) {
    override fun toString(): String = "PortableMcpOAuthCredential(serverId=$serverId, redacted)"
}

@Serializable
internal data class PortableMcpProtectedCredential(
    val authorizationType: String,
    val endpoint: String,
    val values: Map<String, String> = emptyMap(),
    val parameterName: String? = null,
    val parameterValue: String? = null,
) {
    override fun toString(): String = "PortableMcpProtectedCredential(type=$authorizationType, redacted)"
}

/**
 * Portable decrypted credentials serialized strictly in-memory inside an encrypted switch-phone
 * archive and staged on the destination device only as Keystore-wrapped `secrets.enc`.
 */
@Serializable
internal data class PortableSecretsBundle(
    val selectedModules: List<String> = emptyList(),
    val providerApiKeys: Map<String, String> = emptyMap(),
    val providerCredentials: Map<String, ProviderCredential> = emptyMap(),
    val mcpBearerTokens: Map<String, String> = emptyMap(),
    val mcpProtectedCredentials: Map<String, PortableMcpProtectedCredential> = emptyMap(),
    val mcpOAuthCredentials: Map<String, PortableMcpOAuthCredential> = emptyMap(),
    val mcpOAuthCustodianSecrets: Map<String, String> = emptyMap(),
    val apiConnectorCredentials: Map<String, String> = emptyMap(),
    val connectorCredentials: Map<String, String> = emptyMap(),
    val mailCredentials: Map<String, String> = emptyMap(),
    val cloudDriveCredentials: Map<String, String> = emptyMap(),
    val a2aBearerTokens: Map<String, String> = emptyMap(),
    val a2aInboundToken: String? = null,
    val speechCredentials: SpeechCredentials? = null,
    val cloudToolsCredentials: CloudToolsCredentials? = null,
    val plugin2Secrets: Map<String, String> = emptyMap(),
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val restoredProviderApiKeyCiphertexts: Map<String, String> = emptyMap(),
) {
    override fun toString(): String = "PortableSecretsBundle(modules=${selectedModules.size}, redacted)"

    fun hasCredentials(): Boolean =
        providerApiKeys.values.any(String::isNotBlank) ||
            restoredProviderApiKeyCiphertexts.values.any(String::isNotBlank) ||
            providerCredentials.values.any {
                it.accessToken.isNotBlank() || it.refreshToken.isNotBlank() || it.idToken.isNotBlank()
            } ||
            mcpBearerTokens.values.any(String::isNotBlank) ||
            mcpProtectedCredentials.isNotEmpty() ||
            mcpOAuthCredentials.values.any { it.accessToken.isNotBlank() || !it.refreshToken.isNullOrBlank() } ||
            mcpOAuthCustodianSecrets.values.any(String::isNotBlank) ||
            apiConnectorCredentials.values.any(String::isNotBlank) ||
            connectorCredentials.values.any(String::isNotBlank) ||
            mailCredentials.values.any(String::isNotBlank) ||
            cloudDriveCredentials.values.any(String::isNotBlank) ||
            a2aBearerTokens.values.any(String::isNotBlank) ||
            !a2aInboundToken.isNullOrBlank() ||
            plugin2Secrets.values.any(String::isNotBlank) ||
            cloudToolsCredentials?.let { cloud ->
                listOf(
                    cloud.onlineImageApiKey,
                    cloud.deepSeekApiKey,
                    cloud.bailianApiKey,
                    cloud.baiduApiKey,
                    cloud.baiduSecretKey,
                    cloud.tencentSecretId,
                    cloud.tencentSecretKey,
                ).any(String::isNotBlank)
            } == true ||
            speechCredentials?.let { speech ->
                listOf(
                    speech.qwenAsr, speech.qwenTts, speech.doubaoAsr, speech.doubaoTts,
                    speech.geminiTts, speech.minimaxTts, speech.azureAsr, speech.azureTts,
                    speech.baiduAsrApiKey, speech.baiduAsrSecretKey, speech.baiduTtsApiKey, speech.baiduTtsSecretKey,
                    speech.iflytekAsrApiKey, speech.iflytekAsrApiSecret, speech.iflytekTtsApiKey, speech.iflytekTtsApiSecret,
                    speech.tencentAsrSecretId, speech.tencentAsrSecretKey, speech.tencentTtsSecretId, speech.tencentTtsSecretKey,
                    speech.xiaomiAsr, speech.xiaomiTts, speech.deepSeekAsr, speech.deepSeekTts,
                    speech.ossAccessKeyId, speech.ossAccessKeySecret,
                ).any(String::isNotBlank)
            } == true
}
