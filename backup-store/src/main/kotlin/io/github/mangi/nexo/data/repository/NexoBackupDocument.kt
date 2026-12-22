package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.db.ConversationContextCheckpointEntity
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.db.ConversationStateEntity
import io.github.mangi.nexo.data.db.ConversationBranchEntity
import io.github.mangi.nexo.data.db.ConversationMessageOriginEntity
import io.github.mangi.nexo.data.db.ConversationBranchSetupEntity
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.ApprovalPreferenceBackup
import kotlinx.serialization.Serializable
import io.github.mangi.nexo.agent.memory.MemoryEntry

/** Nexo 用户数据备份；旧备份没有角色字段时保留设备上的角色库。 */
@Serializable
data class NexoBackupDocument(
    @kotlinx.serialization.Required val format: String = FORMAT,
    val schemaVersion: Int = SCHEMA_VERSION,
    val exportedAt: Long,
    val providers: List<NexoBackupProvider> = emptyList(),
    val catalogRevision: Int = 0,
    val selectedProviderId: String? = null,
    val selectedModelId: String? = null,
    val modelRoles: ModelRoleSettings? = null,
    val agentPermissionMode: AgentPermissionMode = AgentPermissionMode.SMART_APPROVAL,
    val approvalPreferences: ApprovalPreferenceBackup? = null,
    val conversations: List<ConversationEntity> = emptyList(),
    val messages: List<ConversationMessageEntity> = emptyList(),
    val contextCheckpoints: List<ConversationContextCheckpointEntity> = emptyList(),
    val branches: List<ConversationBranchEntity> = emptyList(),
    val messageOrigins: List<ConversationMessageOriginEntity> = emptyList(),
    val branchSetups: List<ConversationBranchSetupEntity> = emptyList(),
    val conversationState: ConversationStateEntity? = null,
    val memoryMd: String = "",
    val memoryScopes: List<NexoBackupMemoryScope> = emptyList(),
    val memoryEntries: List<MemoryEntry> = emptyList(),
    val roleplay: CharacterBackupData? = null,
    val includedContents: Set<NexoBackupContent> = NexoBackupContent.entries.toSet(),
) {
    companion object {
        const val FORMAT = "nexo-backup"
        // 旧版会把未知原生 Provider 当作 OpenAI-compatible，必须通过备份版本阻止错误恢复。
        const val SCHEMA_VERSION = 9
    }
}

@Serializable
data class NexoBackupMemoryScope(
    val type: String,
    val id: String,
    val content: String,
)

enum class NexoBackupImportMode {
    REPLACE,
    MERGE,
}

fun mergeBackupMarkdownMemory(existing: String, incoming: String, maxBytes: Int = 512 * 1024): String {
    val cur = existing.trim()
    val add = incoming.trim()
    if (add.isBlank()) return cur
    if (cur.isBlank()) return add
    if (cur.contains(add)) return cur
    val separator = "\n\n<!-- Nexo 导入记忆 -->\n\n"
    val combined = cur + separator + add
    if (combined.toByteArray(Charsets.UTF_8).size <= maxBytes) return combined
    val remaining = (maxBytes - (cur + separator).toByteArray(Charsets.UTF_8).size).coerceAtLeast(0)
    if (remaining < 32) return cur
    val trimmedAdd = add.toByteArray(Charsets.UTF_8).copyOf(remaining).toString(Charsets.UTF_8)
        .dropLastWhile { it == '\uFFFD' }
        .trimEnd()
    return if (trimmedAdd.isBlank()) cur else cur + separator + trimmedAdd
}
