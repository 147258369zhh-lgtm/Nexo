package io.github.mangi.nexo.data.repository

data class NexoBackupSummary(
    val providerCount: Int,
    val modelCount: Int,
    val conversationCount: Int,
    val messageCount: Int,
    val memoryBytes: Int,
    val characterCount: Int = 0,
    val privateFileCount: Int = 0,
    val privateBytes: Long = 0L,
    val encrypted: Boolean = false,
    val restartRequired: Boolean = false,
    val includedContents: Set<NexoBackupContent> = NexoBackupContent.entries.toSet(),
    val fullArchive: Boolean = false,
    val legacySource: Boolean = false,
    val inspectionOnly: Boolean = false,
    val sourceApplicationId: String? = null,
    val sourceVersionName: String? = null,
    val migrationSchemaVersion: Int? = null,
    val selectedModules: Set<io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId> = emptySet(),
    val moduleItemCounts: Map<io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId, Int> = emptyMap(),
    val moduleBytes: Map<io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId, Long> = emptyMap(),
    val excludedLinuxBytes: Long = 0L,
    val excludedLocalModelBytes: Long = 0L,
)

class NexoBackupException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)
