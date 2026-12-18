package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.ui.model.AgentChatMessageUi
import io.github.mangi.nexo.ui.model.AgentChatUiState
import io.github.mangi.nexo.ui.model.UserMessageUi

/** 以用户轮次为边界同步裁剪展示消息与模型上下文。 */
internal object AgentConversationRevisionReducer {
    data class Boundary(
        val userMessage: UserMessageUi,
        val userMessageIndex: Int,
        val historyPrefix: List<ConversationMessage>,
        val journalPrefix: List<ConversationMessage> = historyPrefix,
        val laterTurnCount: Int,
        val contextWasCompacted: Boolean,
        val sourcePluginIds: Set<String> = emptySet(),
        val sourcePluginRequestIds: Set<String> = emptySet(),
    )

    fun boundary(state: AgentChatUiState, targetMessageId: String): Boundary? {
        val targetIndex = state.messages.indexOfFirst { it.id == targetMessageId }
        if (targetIndex < 0) return null
        val userMessageIndex = (targetIndex downTo 0).firstOrNull { index ->
            state.messages[index] is UserMessageUi
        } ?: return null
        val userMessage = state.messages[userMessageIndex] as UserMessageUi
        val userMessageIndices = state.messages.indices.filter { state.messages[it] is UserMessageUi }
        val targetUserOrdinal = userMessageIndices.indexOf(userMessageIndex)
        if (targetUserOrdinal < 0) return null

        val source = state.journal.ifEmpty { state.history }
        val historyUserIndices = source.indices.filter { source[it].role == "user" && !source[it].contextSummary }
        // 旧版本可能已经丢失前缀；只能对已有记录做尾部对齐，不能伪造恢复。
        val retainedUserOrdinal = historyUserIndices.size - (userMessageIndices.size - targetUserOrdinal)
        val historyIndex = historyUserIndices.lastOrNull { source[it].messageId == userMessage.id }
            ?: historyUserIndices.getOrNull(retainedUserOrdinal)
        val matchedUser = historyIndex?.let(source::get)?.takeIf { it.messageId == userMessage.id }
        val rawPrefix = historyIndex?.let(source::take).orEmpty()
        val targetTurn = rawPrefix.sumOf { it.compactedUserTurns + if (it.role == "user" && !it.contextSummary) 1 else 0 } + 1
        var turns = 0
        val prefix = rawPrefix.filter { message ->
            val keep = !message.contextSummary || turns + message.summaryThroughUserTurn < targetTurn
            turns += message.compactedUserTurns + if (message.role == "user" && !message.contextSummary) 1 else 0
            keep
        }
        val retained = historyIndex?.let { index ->
            if (state.journal.isEmpty()) null else CompactedConversationPrefix.atBoundary(
                state.history, source.take(index + 1), includeBoundary = false,
            )
        }
        val compacted = historyIndex == null || prefix.size != rawPrefix.size

        return Boundary(
            userMessage = userMessage,
            userMessageIndex = userMessageIndex,
            historyPrefix = retained ?: prefix,
            journalPrefix = prefix,
            laterTurnCount = userMessageIndices.size - targetUserOrdinal - 1,
            contextWasCompacted = compacted,
            sourcePluginIds = matchedUser?.sourcePluginIds.orEmpty(),
            sourcePluginRequestIds = matchedUser?.sourcePluginRequestIds.orEmpty(),
        )
    }

    fun deleteFromTurn(state: AgentChatUiState, targetMessageId: String): AgentChatUiState? {
        val boundary = boundary(state, targetMessageId) ?: return null
        return state.copy(
            messages = state.messages.take(boundary.userMessageIndex),
            history = boundary.historyPrefix,
            journal = boundary.journalPrefix,
            messageEdit = null,
        )
    }

    fun visibleMessagesForEdit(
        messages: List<AgentChatMessageUi>,
        targetMessageId: String?,
    ): List<AgentChatMessageUi> {
        if (targetMessageId == null) return messages
        val targetIndex = messages.indexOfFirst { it.id == targetMessageId }
        return if (targetIndex < 0) messages else messages.take(targetIndex + 1)
    }
}
