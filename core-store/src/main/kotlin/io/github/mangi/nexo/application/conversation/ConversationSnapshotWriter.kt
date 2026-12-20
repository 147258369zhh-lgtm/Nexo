package io.github.mangi.nexo.application.conversation

import io.github.mangi.nexo.data.db.ConversationDao
import io.github.mangi.nexo.data.db.ConversationStateEntity
import io.github.mangi.nexo.data.db.writeBranches

/** The metadata available even when a conversation's messages have not been loaded. */
interface ConversationSaveState {
    val title: String
    val updatedAt: Long
    val isPinned: Boolean
    val isConversationLoaded: Boolean
}

/**
 * Called inside the same transaction as messages and checkpoints. A null deletion set means
 * a complete replacement. An explicit set protects conversations added by background jobs.
 */
suspend fun <S : ConversationSaveState> ConversationDao.writeConversationSnapshot(
    selectedConversationId: String?,
    current: Map<String, S>,
    previous: Map<String, S>,
    branchDrafts: List<ConversationBranchDraft>,
    deletedConversationIds: Set<String>?,
    onPhase: (String) -> Unit,
    writeLoaded: suspend (id: String, state: S, old: S?, createdAt: Long?) -> Unit,
) {
    val stored = conversationIdentities().associateBy { it.id }
    onPhase("delete_conversations")
    val toDelete = if (deletedConversationIds != null) {
        deletedConversationIds.filter { it !in current && it in stored }
    } else {
        (stored.keys - current.keys).toList()
    }
    toDelete.forEach { deleteConversation(it) }
    for ((id, state) in current) {
        if (!state.isConversationLoaded) {
            val row = stored[id] ?: continue
            if (row.title != state.title || row.updatedAt != state.updatedAt || row.isPinned != state.isPinned) {
                updateConversationTitle(id, state.title, state.updatedAt, state.isPinned)
            }
            continue
        }
        val old = previous[id].takeIf { id in stored && it?.isConversationLoaded == true }
        if (old === state) continue
        writeLoaded(id, state, old, stored[id]?.createdAt)
    }
    onPhase("write_branches")
    writeBranches(branchDrafts, current.keys)
    onPhase("write_selection")
    val selected = selectedConversationId?.takeIf { it in current }
        ?: current.maxByOrNull { it.value.updatedAt }?.key
    if (selected == null) deleteState()
    else insertState(ConversationStateEntity(selectedConversationId = selected))
}
