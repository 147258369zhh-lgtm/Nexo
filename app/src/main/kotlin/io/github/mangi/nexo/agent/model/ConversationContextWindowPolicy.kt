package io.github.mangi.nexo.agent.model

/** A conversation override replaces that model's configured window for this conversation only. */
internal object ConversationContextWindowPolicy {
    fun effective(modelWindow: Int?, conversationOverride: Int?): Int? =
        conversationOverride?.takeIf { it > 0 } ?: modelWindow?.takeIf { it > 0 }
}
