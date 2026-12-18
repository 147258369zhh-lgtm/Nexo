package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationContextWindowPolicyTest {
    @Test
    fun positiveConversationOverrideTakesPrecedenceAndInvalidValuesFallBack() {
        assertEquals(1_000_000, AgentModelConversationContextWindowPolicy.effective(32_000, 1_000_000))
        assertEquals(8_192, AgentModelConversationContextWindowPolicy.effective(32_000, 8_192))
        assertEquals(32_000, AgentModelConversationContextWindowPolicy.effective(32_000, null))
        assertEquals(32_000, AgentModelConversationContextWindowPolicy.effective(32_000, 0))
        assertEquals(32_000, AgentModelConversationContextWindowPolicy.effective(32_000, -1))
        assertEquals(null, AgentModelConversationContextWindowPolicy.effective(null, null))
    }
}
