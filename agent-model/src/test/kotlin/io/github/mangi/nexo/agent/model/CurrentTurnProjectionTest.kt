package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.model.ProviderTypes
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class CurrentTurnProjectionTest {
    private fun project(compact: Boolean = false, rewrite: Boolean = false, resume: Boolean = false): JSONArray {
        val messages = JSONArray().put(AgentConversationCodec.userTextMessage("history"))
            .put(AgentConversationCodec.userTextMessage("latest"))
            .put(AgentConversationCodec.userTextMessage("observation").put("_nexo_observation", true))
        PromptConversationBuilder.prepareCurrentTurn(
            messages, ProviderTypes.GEMINI, "rewrite-input", "op", "user-op", setOf("source"), setOf("request"),
            "screen-only", compact, rewrite, resume,
        ) {
            check(!compact && !rewrite && !resume)
            true
        }
        return messages
    }

    @Test fun onlyActualUserGetsPluginProvenanceAndTransientScreenData() {
        val messages = project()
        val current = messages.getJSONObject(1)
        assertTrue(GeminiEphemeralState.isRunStart(current))
        assertEquals("request", current.getJSONArray(AgentConversationCodec.PLUGIN_SOURCE_REQUESTS).getString(0))
        val saved = AgentConversationCodec.durableMessage(current)
        assertEquals("user-op", saved.messageId)
        assertEquals("op", saved.historyRunId)
        assertEquals(true, saved.onDeviceOnly)
        assertFalse(saved.toString().contains("screen-only"))
        assertFalse(messages.getJSONObject(2).has("_nexo_message_id"))
    }

    @Test fun compactAndResumeRemoveOnlyActualUserAndRewriteDoesNotReuseMetadata() {
        for (messages in listOf(project(compact = true), project(resume = true))) {
            assertEquals(2, messages.length())
            assertEquals("history", messages.getJSONObject(0).getString("content"))
            assertEquals("observation", messages.getJSONObject(1).getString("content"))
        }
        val rewritten = project(rewrite = true).getJSONObject(1)
        assertTrue(rewritten.getString("content").contains("rewrite-input"))
        assertFalse(rewritten.has("_nexo_message_id"))
        assertTrue(GeminiEphemeralState.isRunStart(rewritten))
    }
}
