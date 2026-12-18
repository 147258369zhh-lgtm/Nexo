package io.github.mangi.nexo.agent.model

/** A conversation override replaces that model's configured window for this conversation only. */
object AgentModelConversationContextWindowPolicy {
    fun effective(modelWindow: Int?, conversationOverride: Int?): Int? =
        conversationOverride?.takeIf { it > 0 } ?: modelWindow?.takeIf { it > 0 }
}
