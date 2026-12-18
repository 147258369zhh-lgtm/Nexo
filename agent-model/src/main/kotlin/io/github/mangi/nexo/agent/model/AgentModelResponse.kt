package io.github.mangi.nexo.agent.model

/** Successful text-model delivery and its durable transcript/context snapshot. */
sealed interface AgentModelResponse {
    data class Text(
        val content: String,
        val reasoningContent: String = "",
        val transcript: List<ConversationMessage> = emptyList(),
        val contextSnapshot: AgentContextSnapshot? = null,
    ) : AgentModelResponse
}
