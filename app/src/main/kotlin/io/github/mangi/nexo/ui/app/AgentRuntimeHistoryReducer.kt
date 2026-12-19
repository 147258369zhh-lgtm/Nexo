package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.RuntimeHistoryMerge
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.UserMessageUi

/** live result 与 outbox recovery 共用的 history 幂等提交点。 */
internal object AgentRuntimeHistoryReducer {
    data class Outcome(
        val state: AgentChatHomeUiState,
        val alreadyApplied: Boolean,
    )

    fun apply(
        state: AgentChatHomeUiState,
        runId: String,
        additions: List<ConversationMessage>,
        snapshot: AgentContextSnapshot? = null,
        retainPendingSupplements: Boolean = snapshot != null,
        onDeviceOnly: Boolean? = null,
    ): Outcome {
        val merged = RuntimeHistoryMerge.apply(
            state.history, state.journal, state.appliedRuntimeRunIds, runId, additions, snapshot,
            retainPendingSupplements, onDeviceOnly,
        ) {
            state.messages.asSequence().filterIsInstance<UserMessageUi>()
                .map { ConversationMessage("user", it.content, messageId = it.id) }
        } ?: return Outcome(state, alreadyApplied = true)
        return Outcome(
            state = state.copy(
                journal = merged.journal,
                history = merged.history,
                appliedRuntimeRunIds = merged.appliedRunIds,
            ),
            alreadyApplied = false,
        )
    }

    fun wasApplied(state: AgentChatHomeUiState, runId: String): Boolean =
        runId in state.appliedRuntimeRunIds

}
