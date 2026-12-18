package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.UserMessageUi

internal object ChatPromptDispatch {
    fun acknowledgesPrompt(event: AgentEvent): Boolean =
        event is AgentEvent.ProviderResponseStarted && event.httpCode in 200..299

    fun confirm(state: AgentChatHomeUiState, runId: String): AgentChatHomeUiState {
        val index = state.messages.indexOfLast {
            it is UserMessageUi && it.promptOptimizationPendingRunId == runId
        }
        if (index < 0) return state
        val user = state.messages[index] as UserMessageUi
        val prompt = user.promptOptimizedContent ?: return state
        val messages = state.messages.toMutableList().apply {
            this[index] = user.copy(promptOptimizationPendingRunId = null)
        }
        fun updateHistory(history: List<ConversationMessage>) = history.map { message ->
            if (message.role == "user" && message.messageId == user.id) replaceText(message, prompt) else message
        }
        return state.copy(messages = messages, history = updateHistory(state.history), journal = updateHistory(state.journal))
    }

    private fun replaceText(
        message: ConversationMessage,
        prompt: String,
    ): ConversationMessage {
        if (message.contentJson.isEmpty()) return message.copy(content = prompt)
        val json = AgentConversationCodec.toJsonObject(message)
        val firstPart = json.optJSONArray("content")?.optJSONObject(0)
        if (firstPart?.optString("type") != "text") return message
        firstPart.put("text", prompt)
        return AgentConversationCodec.fromJsonObject(json)
    }
}
