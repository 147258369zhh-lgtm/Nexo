package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.agent.model.AuxiliaryHistoryPrivacy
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
        if (runId in state.appliedRuntimeRunIds) {
            return Outcome(state, alreadyApplied = true)
        }
        val validSnapshot = snapshot?.takeIf { it.operationId == runId }
        val accepted = state.messages.filterIsInstance<UserMessageUi>().filter { it.id.startsWith("user-$runId-supplement-") }
        val restricted = onDeviceOnly == true || additions.any { it.onDeviceOnly == true ||
            (it.role == "user" && it.onDeviceOnly == null && AuxiliaryHistoryPrivacy.legacyUserRequiresDevice(it)) } ||
            validSnapshot?.messages.orEmpty().any { it.historyRunId == runId && it.onDeviceOnly == true } ||
            accepted.any { AuxiliaryHistoryPrivacy.legacyUserRequiresDevice(ConversationMessage("user", it.content)) }
        fun tag(message: ConversationMessage) =
            if ((!restricted && onDeviceOnly == null) || (message.historyRunId.isNotEmpty() && message.historyRunId != runId)) message
            else message.copy(historyRunId = runId, onDeviceOnly = restricted)
        fun protectOwner(message: ConversationMessage) =
            if (restricted && (message.historyRunId == runId || message.messageId == "user-$runId" ||
                    message.messageId.startsWith("user-$runId-supplement-")))
                tag(message) else message
        val original = state.history.map(::protectOwner)
        val attributed = additions.map(::tag)
        val consumedSupplements = maxOf(additions.count { it.role == "user" }, validSnapshot?.consumedSupplementCount ?: 0)
        val pendingSupplements = if (!retainPendingSupplements) emptyList() else accepted
            .sortedBy { it.id.substringAfterLast('-').toIntOrNull() ?: 0 }
            .drop(consumedSupplements)
            .map { tag(AgentConversationCodec.durableUserMessage(it.content, emptyList()).copy(messageId = it.id)) }
        val history = if (validSnapshot != null) {
            val currentTurns = state.history.sumOf { it.compactedUserTurns + if (it.role == "user") 1 else 0 }
            val extra = (currentTurns - validSnapshot.consumedUserTurns).coerceAtLeast(0)
            val users = state.history.indices.filter { state.history[it].role == "user" }
            val laterHistory = if (extra > 0) state.history.drop(users.takeLast(extra).first()) else emptyList()
            // 快照与 transcript 独立落盘；崩溃时仍须接上快照之后已完成的批次。
            val covered = validSnapshot.consumedTranscriptMessages ?: additions.size
            require(covered in 0..additions.size || additions.isEmpty()) { "Invalid context transcript boundary" }
            validSnapshot.messages.map(::protectOwner) + attributed.drop(covered) + laterHistory.map(::protectOwner) + pendingSupplements
        } else original + attributed + pendingSupplements
        return Outcome(
            state = state.copy(
                journal = state.journal.ifEmpty { state.history }.map(::protectOwner) + attributed + pendingSupplements,
                history = history,
                appliedRuntimeRunIds = state.appliedRuntimeRunIds + runId,
            ),
            alreadyApplied = false,
        )
    }

    fun wasApplied(state: AgentChatHomeUiState, runId: String): Boolean =
        runId in state.appliedRuntimeRunIds

}
