package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.model.AgentFileReferencePolicy
import io.github.mangi.nexo.agent.model.AgentInvocationReferences
import io.github.mangi.nexo.ui.model.AgentChatUiState
import io.github.mangi.nexo.ui.model.QueuedMessageUi
import io.github.zhh_lgtm.nexo.run.ChatMessageQueue
import io.github.zhh_lgtm.nexo.run.ChatQueueDraft

/** Projects chat queue transitions onto the app's conversation state. */
internal object AgentMessageQueueReducer {
    private val queue = ChatMessageQueue(
        itemId = QueuedMessageUi::id,
        isInterrupt = QueuedMessageUi::immediateInterrupt,
        markInterrupt = { item, flag -> item.copy(immediateInterrupt = flag) },
    )

    fun canSupplement(item: QueuedMessageUi): Boolean =
        item.content.trim().length in 1..12_000 && item.pendingImages.isEmpty() &&
            item.pendingFileReferences.isEmpty() && item.selectedSkillIds.isEmpty() &&
            AgentInvocationReferences.parse(item.content).isEmpty()

    fun enqueue(state: AgentChatUiState, item: QueuedMessageUi): AgentChatUiState = state.copy(
        input = "",
        pendingImages = emptyList(),
        pendingFileReferences = emptyList(),
        messageEdit = null,
        queuedMessages = queue.enqueue(state.queuedMessages, item),
    )

    fun promoteToInterrupt(state: AgentChatUiState, id: String): Pair<AgentChatUiState, QueuedMessageUi?> {
        val (next, candidate) = queue.promoteToInterrupt(state.queuedMessages, id, state.isStreaming, state.isCompacting)
        return state.withQueue(next) to candidate
    }

    fun recallToDraft(state: AgentChatUiState, currentInputText: String, id: String): AgentChatUiState? {
        val (next, candidate) = queue.recall(state.queuedMessages, id)
        if (candidate == null) return null
        val draft = ChatQueueDraft(
            text = candidate.content,
            images = candidate.pendingImages,
            files = candidate.pendingFileReferences,
            selectedSkillIds = candidate.selectedSkillIds,
        ).restoreOver(currentInputText, state.pendingImages, state.pendingFileReferences, { it.id }, { it.id })
        return state.copy(
            input = draft.text,
            pendingImages = draft.images,
            pendingFileReferences = draft.files,
            selectedSkillIds = draft.selectedSkillIds,
            queuedMessages = next,
            inputSyncVersion = state.inputSyncVersion + 1,
            focusInputOnSync = true,
        )
    }

    fun remove(state: AgentChatUiState, id: String): AgentChatUiState =
        state.withQueue(queue.remove(state.queuedMessages, id))

    fun clearInterruptFlags(state: AgentChatUiState): AgentChatUiState =
        state.withQueue(queue.clearInterruptFlags(state.queuedMessages))

    fun nextToSendAfterRun(state: AgentChatUiState, stoppedByUser: Boolean): Pair<AgentChatUiState, QueuedMessageUi?> {
        val (next, candidate) = queue.nextToSendAfterRun(state.queuedMessages, stoppedByUser)
        return state.withQueue(next) to candidate
    }

    /** Passed to the run launcher; only a successfully registered run publishes this state. */
    fun stateForDispatch(state: AgentChatUiState, item: QueuedMessageUi, terminalToolsEnabled: Boolean): AgentChatUiState? {
        if (!AgentFileReferencePolicy.canSend(item.pendingFileReferences.map { it.reference }, terminalToolsEnabled)) return null
        return remove(state, item.id)
    }

    private fun AgentChatUiState.withQueue(next: List<QueuedMessageUi>): AgentChatUiState =
        if (next === queuedMessages) this else copy(queuedMessages = next)
}
