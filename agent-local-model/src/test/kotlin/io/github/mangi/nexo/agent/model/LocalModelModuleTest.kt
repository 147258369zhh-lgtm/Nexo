package io.github.mangi.nexo.agent.model

import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalModelModuleTest {
    @Test
    fun speculationPolicyGatesPlainTextAndDisablesForToolsOrThinking() {
        val plain = JSONArray().put(JSONObject().put("role", "user").put("content", "hello"))
        assertTrue(LiteRtLmSpeculationPolicy.isPlainTextChat(isChat = true, tools = JSONArray(), messages = plain))
        assertFalse(
            LiteRtLmSpeculationPolicy.isPlainTextChat(
                isChat = true,
                tools = JSONArray().put(JSONObject().put("type", "function")),
                messages = plain,
            ),
        )
        assertEquals(
            SpeculativeDecodingMode.ADAPTIVE,
            LiteRtLmSpeculationPolicy.conversationMode(
                engineMode = SpeculativeDecodingMode.ADAPTIVE,
                plainTextChat = true,
                thinking = false,
                hasImages = false,
            ),
        )
        assertEquals(
            SpeculativeDecodingMode.OFF,
            LiteRtLmSpeculationPolicy.conversationMode(
                engineMode = SpeculativeDecodingMode.ADAPTIVE,
                plainTextChat = true,
                thinking = true,
                hasImages = false,
            ),
        )
    }
}
