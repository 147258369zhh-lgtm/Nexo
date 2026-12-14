package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationContextWindowPolicyTest {
    @Test
    fun currentConversationOverrideCanRaiseOrLowerModelWindow() {
        assertEquals(1_000_000, ConversationContextWindowPolicy.effective(32_000, 1_000_000))
        assertEquals(8_192, ConversationContextWindowPolicy.effective(32_000, 8_192))
    }

    @Test
    fun absentOrInvalidOverrideUsesModelConfiguredWindow() {
        assertEquals(32_000, ConversationContextWindowPolicy.effective(32_000, null))
        assertEquals(32_000, ConversationContextWindowPolicy.effective(32_000, 0))
        assertEquals(null, ConversationContextWindowPolicy.effective(null, null))
    }
}
