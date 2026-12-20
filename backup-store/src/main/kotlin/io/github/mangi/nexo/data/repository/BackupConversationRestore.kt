package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.db.CharacterDao
import io.github.mangi.nexo.data.db.ConversationBranchSetupEntity
import io.github.mangi.nexo.data.db.ConversationDao
import kotlinx.coroutines.ensureActive

internal suspend fun replaceConversationsAndRoleplay(
    dao: ConversationDao,
    openCharacterDao: () -> CharacterDao,
    characters: CharacterBackupStore<*>,
    staged: NexoBackupJsonStreams.StagedDocument<NexoBackupDocument>,
    document: NexoBackupDocument,
    avatarPaths: Map<String, String>,
    cancellation: kotlin.coroutines.CoroutineContext,
    onPhase: (String) -> Unit,
) {
    onPhase("clear_conversations")
    dao.deleteMessages()
    dao.deleteContextCheckpoints()
    dao.deleteConversations()
    dao.deleteState()
    onPhase("restore_conversations")
    staged.conversations { row ->
        cancellation.ensureActive()
        dao.insertConversations(listOf(characters.remapConversation(row, avatarPaths)))
    }
    onPhase("restore_messages")
    staged.messages {
        cancellation.ensureActive()
        dao.insertMessages(listOf(it))
    }
    onPhase("restore_checkpoints")
    staged.checkpoints {
        cancellation.ensureActive()
        dao.insertContextCheckpoints(listOf(it))
    }
    document.conversationState?.let { dao.insertState(it) }
    onPhase("restore_branches")
    staged.branches { cancellation.ensureActive(); dao.insertBranch(it) }
    staged.origins { cancellation.ensureActive(); dao.insertMessageOrigin(it) }
    staged.setups {
        cancellation.ensureActive()
        dao.insertBranchSetup(it.forRestore())
    }
    onPhase("restore_roleplay")
    document.roleplay?.let { roleplay ->
        openCharacterDao().replaceAll(
            roleplay.characters.map { it.copy(avatarPath = avatarPaths[it.id]) }, roleplay.persona,
        )
    }
}

internal suspend fun mergeConversationsAndRoleplay(
    dao: ConversationDao,
    openCharacterDao: () -> CharacterDao,
    characters: CharacterBackupStore<*>,
    staged: NexoBackupJsonStreams.StagedDocument<NexoBackupDocument>,
    document: NexoBackupDocument,
    avatarPaths: Map<String, String>,
    cancellation: kotlin.coroutines.CoroutineContext,
    onPhase: (String) -> Unit,
) {
    val existingConversationIds = dao.conversationIdentities().mapTo(hashSetOf()) { it.id }
    val existingMessageIds = dao.allMessageIds().toHashSet()
    val importedConversationIds = hashSetOf<String>()
    val remappedMessageIds = hashMapOf<String, String>()

    onPhase("restore_conversations")
    staged.conversations { row ->
        cancellation.ensureActive()
        if (row.id !in existingConversationIds) {
            dao.insertConversations(listOf(characters.remapConversation(row, avatarPaths)))
            importedConversationIds += row.id
            existingConversationIds += row.id
        }
    }
    onPhase("restore_messages")
    staged.messages { msg ->
        cancellation.ensureActive()
        if (msg.conversationId in importedConversationIds) {
            val safeId = if (existingMessageIds.add(msg.id)) {
                msg.id
            } else {
                var candidate = java.util.UUID.randomUUID().toString()
                while (!existingMessageIds.add(candidate)) {
                    candidate = java.util.UUID.randomUUID().toString()
                }
                remappedMessageIds[msg.id] = candidate
                candidate
            }
            dao.insertMessages(listOf(if (safeId == msg.id) msg else msg.copy(id = safeId)))
        }
    }
    onPhase("restore_checkpoints")
    staged.checkpoints { checkpoint ->
        cancellation.ensureActive()
        if (checkpoint.conversationId in importedConversationIds) {
            dao.insertContextCheckpoints(listOf(checkpoint))
        }
    }
    if (dao.state() == null) {
        document.conversationState?.takeIf {
            it.selectedConversationId.isBlank() || it.selectedConversationId in existingConversationIds
        }?.let { dao.insertState(it) }
    }
    onPhase("restore_branches")
    staged.branches { branch ->
        cancellation.ensureActive()
        if (branch.conversationId in importedConversationIds) {
            dao.insertBranch(branch)
        }
    }
    staged.origins { origin ->
        cancellation.ensureActive()
        if (origin.conversationId in importedConversationIds) {
            val mappedMessageId = remappedMessageIds[origin.messageId] ?: origin.messageId
            dao.insertMessageOrigin(if (mappedMessageId == origin.messageId) origin else origin.copy(messageId = mappedMessageId))
        }
    }
    staged.setups { setup ->
        cancellation.ensureActive()
        if (setup.conversationId in importedConversationIds) {
            dao.insertBranchSetup(setup.forRestore())
        }
    }
    onPhase("restore_roleplay")
    document.roleplay?.let { roleplay ->
        val characterDao = openCharacterDao()
        val existingCharIds = characterDao.characterRows().mapTo(hashSetOf()) { it.id }
        roleplay.characters.forEach { character ->
            if (character.id !in existingCharIds) {
                characterDao.upsertCharacter(character.copy(avatarPath = avatarPaths[character.id]))
                existingCharIds += character.id
            }
        }
        if (characterDao.personaRow() == null) {
            roleplay.persona?.let { characterDao.upsertPersona(it) }
        }
    }
}

// 换代次以免复用目标设备旧回执；已经放弃的继承不能因导入重新启用。
internal fun ConversationBranchSetupEntity.forRestore(): ConversationBranchSetupEntity {
    val abandoned = completionMode == "current_settings"
    return copy(
        setupId = java.util.UUID.randomUUID().toString(),
        completedAt = completedAt.takeIf { abandoned },
        completionMode = completionMode.takeIf { abandoned },
        errorCode = null,
    )
}
