package io.github.mangi.nexo.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentUiHandoffPayloadTest {
    @Test fun pluginSourcesRoundTripForInitialAndSupplementalInput() {
        val payload = AgentUiHandoffPayload(
            conversationId = "conversation",
            sourcePluginIds = setOf("test.initial"),
            sourcePluginRequestIds = setOf("00000000-0000-4000-8000-000000000001"),
            supplements = listOf(AgentUiHandoffPayload.Supplement(
                index = 1, text = "draft", createdAt = 12, sourcePluginIds = setOf("test.supplement"),
                sourcePluginRequestIds = setOf("00000000-0000-4000-8000-000000000002"),
            )),
        )
        assertEquals(payload, AgentUiHandoffPayload.from(payload.toJson()))
        assertEquals(emptySet<String>(), AgentUiHandoffPayload.from("legacy-id").sourcePluginIds)
        assertEquals(emptySet<String>(), AgentUiHandoffPayload.from("legacy-id").sourcePluginRequestIds)
    }

    @Test fun selectedSkillsRoundTripAndOlderPayloadsDefaultToNone() {
        val payload = AgentUiHandoffPayload(
            conversationId = "conversation",
            selectedSkillIds = listOf("writing", "search"),
        )
        assertEquals(listOf("writing", "search"), AgentUiHandoffPayload.from(payload.toJson()).selectedSkillIds)
        assertEquals(
            emptyList<String>(),
            AgentUiHandoffPayload.from("""{"type":"agent_ui_handoff","version":2,"conversationId":"old"}""").selectedSkillIds,
        )
    }
}
