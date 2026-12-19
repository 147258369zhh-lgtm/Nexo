package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.db.ProviderEntity
import io.github.mangi.nexo.data.db.ProviderModelEntity
import kotlinx.serialization.Serializable

@Serializable
data class NexoBackupProvider(
    val provider: ProviderEntity,
    val models: List<ProviderModelEntity> = emptyList(),
)

/** Retain only keys and the per-revision message types needed to validate the next pass. */
object BackupRecordValidation {
    data class Counts(val conversations: Int, val messages: Int)

    suspend fun validate(
        staged: NexoBackupJsonStreams.StagedDocument<*>,
        includeChats: Boolean,
        selectedConversationId: String?,
        roleplay: CharacterBackupData?,
        characters: CharacterBackupStore<*>,
        memories: CharacterMemoryStore,
    ): Counts {
        val conversationIds = mutableSetOf<String>()
        val revisionConversationIds = mutableSetOf<String>()
        val bindingIds = mutableSetOf<String>()
        try {
            val storyKeys = mutableSetOf<String>()
            staged.conversations { row ->
                if (!includeChats) throw NexoBackupException("备份内容与清单不一致")
                if (row.id.isBlank() || !conversationIds.add(row.id)) {
                    throw NexoBackupException("备份中的会话存在重复或无效 ID")
                }
                if (row.revisionsJson.isNotBlank()) revisionConversationIds += row.id
                characters.validateBindings(listOf(row)).forEach {
                    bindingIds += it.characterId
                    storyKeys += memories.storyKey(row.id)
                }
            }
            if (selectedConversationId != null && selectedConversationId !in conversationIds) {
                throw NexoBackupException("备份中的当前会话不存在")
            }
            val messageIds = mutableMapOf<String, String>()
            val messagePositions = mutableSetOf<Pair<String, Int>>()
            val revisionMessageTypes = mutableMapOf<String, MutableMap<String, String>>()
            var messageCount = 0
            staged.messages { row ->
                if (row.conversationId !in conversationIds) throw NexoBackupException("备份中的消息缺少所属会话")
                if (row.id.isBlank() || messageIds.put(row.id, row.conversationId) != null) throw NexoBackupException("备份中的消息 ID 重复")
                if (!messagePositions.add(row.conversationId to row.sortIndex)) throw NexoBackupException("备份中的消息顺序重复")
                if (row.conversationId in revisionConversationIds) {
                    revisionMessageTypes.getOrPut(row.conversationId) { mutableMapOf() }[row.id] = row.type
                }
                messageCount++
            }
            staged.conversations { row ->
                characters.validateRevisions(row, revisionMessageTypes[row.id].orEmpty())
            }
            val checkpointIds = mutableSetOf<String>()
            staged.checkpoints { row ->
                if (row.conversationId !in conversationIds) throw NexoBackupException("备份中的上下文检查点缺少所属会话")
                if (!checkpointIds.add(row.conversationId)) throw NexoBackupException("备份中的上下文检查点重复")
            }
            roleplay?.let { characters.validate(it, bindingIds, storyKeys) }
            val branches = mutableMapOf<String, io.github.mangi.nexo.data.db.ConversationBranchEntity>()
            staged.branches { row ->
                if (row.conversationId !in conversationIds || row.familyId.isBlank() || branches.put(row.conversationId, row) != null ||
                    row.historyMode !in setOf("journal", "visible_reconstruction") || row.createdAt < 0 ||
                    (row.sourceConversationId == null) != (row.sourceMessageId == null) ||
                    (row.sourceMessageId == null) != (row.sourceSortIndex == null) ||
                    row.sourceConversationId?.isBlank() == true || row.sourceMessageId?.isBlank() == true ||
                    (row.sourceSortIndex ?: 0) < 0 ||
                    (row.parentConversationId != null && row.parentConversationId != row.sourceConversationId)) {
                    throw NexoBackupException("备份中的分支记录无效")
                }
            }
            val visited = mutableSetOf<String>()
            branches.values.forEach { node ->
                var current: io.github.mangi.nexo.data.db.ConversationBranchEntity? = node
                val path = mutableSetOf<String>()
                while (current != null && current.conversationId !in visited) {
                    if (!path.add(current.conversationId)) throw NexoBackupException("备份中的分支关系存在循环")
                    val parent = current.parentConversationId
                    current = parent?.let { branches[it] ?: throw NexoBackupException("备份中的分支缺少父节点") }
                    if (current != null && current.familyId != node.familyId) throw NexoBackupException("备份中的分支家族不一致")
                }
                visited += path
            }
            val originIds = mutableSetOf<String>()
            staged.origins { row ->
                if (!originIds.add(row.messageId) || messageIds[row.messageId] != row.conversationId ||
                    row.conversationId !in branches || row.sourceConversationId.isBlank() || row.sourceMessageId.isBlank() || row.sourceSortIndex < 0) {
                    throw NexoBackupException("备份中的消息来源无效")
                }
            }
            val setupConversationIds = mutableSetOf<String>()
            val setupIds = mutableSetOf<String>()
            staged.setups { row ->
                if (branches[row.conversationId]?.sourceConversationId == null || !setupConversationIds.add(row.conversationId) ||
                    row.setupId.isBlank() || row.setupId.length > 128 || !setupIds.add(row.setupId) ||
                    row.folderId?.let { it.isBlank() || it.length > 288 } == true ||
                    row.projectId?.let { it.isBlank() || it.length > 288 } == true ||
                    row.contextWindow?.let { it !in 1_024..16_000_000 } == true || row.createdAt < 0 ||
                    row.completedAt?.let { it < row.createdAt } == true ||
                    (row.completedAt == null) != (row.completionMode == null) ||
                    row.completionMode?.let { it !in setOf("inherited", "current_settings") } == true ||
                    row.errorCode?.let { it !in setOf("FOLDER_UNAVAILABLE", "PROJECT_UNAVAILABLE", "SETUP_STORAGE_UNAVAILABLE") } == true ||
                    (row.completedAt != null && row.errorCode != null)) {
                    throw NexoBackupException("备份中的分支配置快照无效")
                }
            }
            return Counts(conversationIds.size, messageCount)
        } catch (failure: IllegalArgumentException) {
            if (failure is NexoBackupException) throw failure
            throw NexoBackupException("备份中的记录或角色数据无效", failure)
        }
    }
}
