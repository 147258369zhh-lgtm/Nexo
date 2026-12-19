package io.github.mangi.nexo.application.backup

import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import kotlinx.serialization.Serializable

const val SWITCH_BACKUP_FORMAT: String = "nexo-switch-backup"
// v1 did not carry knowledge tables or browser bookmarks. Older readers must not
// report successful recovery of a v2 archive while silently dropping these fields.
const val SWITCH_BACKUP_SCHEMA_VERSION: Int = 2
const val SWITCH_MANIFEST_ENTRY: String = "manifest.json"
const val SWITCH_SECRETS_ENTRY: String = "modules/secrets.json"

private val SWITCH_EXCLUDED_POLICIES: List<String> = listOf(
    "raw_sqlite_databases",
    "linux_rootfs",
    "local_model_weights",
    "runtime_and_metrics_dbs",
    "device_local_approvals",
)

@Serializable
data class SwitchPhoneBackupManifest(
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
data class SwitchPhoneModuleManifest(
    val moduleId: String,
    val itemCount: Int = 0,
    val bytes: Long = 0L,
    val entryCount: Int = 0,
    val hasSecrets: Boolean = false,
    val sha256: String,
)

@Serializable
data class SwitchPhoneEntryManifest(
    val path: String,
    val moduleId: String,
    val size: Long,
    val sha256: String,
    val category: String,
    val mode: Int? = null,
)
