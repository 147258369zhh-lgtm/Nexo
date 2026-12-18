package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.model.AgentModelConversationContextWindowPolicy

/** A conversation override replaces that model's configured window for this conversation only. */
internal object ConversationContextWindowPolicy {
    fun effective(modelWindow: Int?, conversationOverride: Int?): Int? =
        AgentModelConversationContextWindowPolicy.effective(modelWindow, conversationOverride)
}
