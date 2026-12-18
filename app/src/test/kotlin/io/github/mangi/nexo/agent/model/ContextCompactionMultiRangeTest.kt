package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextCompactionMultiRangeTest {
    private val config = ModelConfig(
        baseUrl = "https://example.invalid",
        apiKey = "fixture",
        model = "fixture",
        systemPrompt = "固定约束",
        contextWindow = 128_000,
    )

    @Test
    fun compactMultipleCompactsTwoNonOverlappingRangesFromTailBackward() {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", "固定规则"))
        repeat(6) { turn ->
            messages.put(AgentConversationCodec.toJsonObject(ConversationMessage("user", "问题 ${turn + 1}")))
            messages.put(AgentConversationCodec.toJsonObject(ConversationMessage("assistant", "答案细节 ".repeat(200) + "#${turn + 1}")))
        }
        val provider = object : AgentProviderClient {
            override val id = "fixture"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, true, true, true, false, false)
            var calls = 0
            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                calls++
                return ProviderResponse(
                    JSONObject().put("role", "assistant").put("content", "分段摘要#$calls").put("finish_reason", "stop"),
                )
            }
        }
        val compactor = AgentContextCompactor(config, provider, AgentRunController())
        // systemCount = 1; turn1 = 1..2, turn2 = 3..4, turn3 = 5..6 (preserved!), turn4 = 7..8, turn5 = 9..10, turn6 = 11..12 (preserved!)
        val result = kotlinx.coroutines.runBlocking {
            compactor.compactMultiple(
                messages = messages,
                systemCount = 1,
                sensitiveIds = emptySet(),
                selections = listOf(1..4, 7..10),
            )
        }
        assertEquals(2, provider.calls)
        val combined = (0 until result.length()).joinToString("\n") { result.getJSONObject(it).optString("content") }
        assertTrue(combined.contains("分段摘要#1"))
        assertTrue(combined.contains("分段摘要#2"))
        // Preserved middle turn (#3) and final turn (#6) remain intact
        assertTrue(combined.contains("问题 3"))
        assertTrue(combined.contains("问题 6"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun compactMultipleRejectsOverlappingRanges() {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", "固定规则"))
        repeat(4) { turn ->
            messages.put(AgentConversationCodec.toJsonObject(ConversationMessage("user", "问题 ${turn + 1}")))
            messages.put(AgentConversationCodec.toJsonObject(ConversationMessage("assistant", "内容 ".repeat(100))))
        }
        val provider = object : AgentProviderClient {
            override val id = "fixture"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, true, true, true, false, false)
            override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse =
                ProviderResponse(JSONObject().put("role", "assistant").put("content", "ok").put("finish_reason", "stop"))
        }
        kotlinx.coroutines.runBlocking {
            AgentContextCompactor(config, provider, AgentRunController()).compactMultiple(
                messages = messages,
                systemCount = 1,
                sensitiveIds = emptySet(),
                selections = listOf(1..4, 4..6),
            )
        }
    }
}
