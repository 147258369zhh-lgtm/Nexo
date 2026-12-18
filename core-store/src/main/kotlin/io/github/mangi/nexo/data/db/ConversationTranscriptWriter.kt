package io.github.mangi.nexo.data.db

import io.github.mangi.nexo.application.conversation.ConversationBranchDraft

/** Called inside the metadata/checkpoint transaction. Never rewrite the unloaded prefix. */
suspend fun <M> ConversationDao.replaceMessageSuffix(
    id: String,
    start: Int,
    messages: List<M>,
    oldStart: Int?,
    oldMessages: List<M>,
    equivalent: (M, M, Int) -> Boolean,
    encode: (M, Int) -> ConversationMessageEntity?,
    onPhase: (String) -> Unit,
) {
    var prefix = 0
    val aligned = oldStart == start && nextMessageIndex(id) == start + oldMessages.size
    while (aligned && prefix < minOf(oldMessages.size, messages.size)) {
        val before = oldMessages[prefix]
        val after = messages[prefix]
        if (before != after && !equivalent(before, after, start + prefix)) break
        prefix++
    }
    val origins = messageOriginsFrom(id, start + prefix)
    onPhase("delete_message_suffix")
    deleteMessagesFrom(id, start + prefix)
    for (index in prefix until messages.size) {
        onPhase("encode_message")
        val row = encode(messages[index], start + index) ?: continue
        onPhase("write_message")
        insertMessages(listOf(row))
    }
    // Reconnect retained IDs only. Deleted messages must not regain an origin.
    origins.forEach { origin ->
        if (hasMessage(id, origin.messageId)) insertMessageOrigin(origin)
    }
}

suspend fun ConversationDao.writeBranches(drafts: List<ConversationBranchDraft>, current: Set<String>) {
    drafts.filter { it.node.conversationId in current }.forEach { draft ->
        draft.root?.takeIf { it.conversationId in current }?.let { insertBranch(it) }
        val parentId = draft.node.parentConversationId?.takeIf { it in current }
        insertBranch(draft.node.copy(parentConversationId = parentId))
        draft.setup?.let { insertBranchSetup(it) }
        draft.origins.forEach { origin ->
            if (hasMessage(origin.conversationId, origin.messageId)) insertMessageOrigin(origin)
        }
    }
}
