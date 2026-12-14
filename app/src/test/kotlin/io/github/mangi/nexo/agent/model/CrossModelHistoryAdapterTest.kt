package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.model.ProviderTypes
import java.time.ZoneId
import java.time.ZonedDateTime
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrossModelHistoryAdapterTest {

    private fun sampleConfig(
        providerId: String = "p2",
        model: String = "gpt-5",
        providerType: String = ProviderTypes.OPENAI_COMPATIBLE,
        supportsTools: Boolean = true,
        supportsImageInput: Boolean = true,
        thinkingEnabled: Boolean = true,
    ) = AgentModelClient.ModelConfig(
        providerId = providerId,
        providerType = providerType,
        baseUrl = "https://example.com/v1",
        apiKey = "test-key",
        model = model,
        systemPrompt = "system",
        supportsTools = supportsTools,
        supportsImageInput = supportsImageInput,
        thinkingEnabled = thinkingEnabled,
    )

    @Test
    fun switchingFromVisionModelRehydratesRecentUserAndAssistantImagesForNextVisionModel() {
        val history = listOf(
            AgentModelClient.ConversationMessage(
                role = "user",
                content = "请看这张架构图",
                imageRefs = listOf("media://img-user-1"),
            ),
            AgentModelClient.ConversationMessage(
                role = "assistant",
                content = "我生成了一张修改后的图",
                imageRefs = listOf("artifact://art-gen-1"),
                sourceModelKey = "p1:claude-sonnet",
            ),
        )
        val adapted = CrossModelHistoryAdapter.adaptHistoryMessages(
            history = history,
            config = sampleConfig(providerId = "p2", model = "gemini-2.5-pro", supportsImageInput = true),
            simpleChat = false,
            hydrateHistoricalImage = { ref -> "data:image/png;base64,iVBOR_${ref.hashCode()}" },
        )

        // User turn gets hydrated image_url block; assistant image is surfaced via an observation user message.
        assertEquals(3, adapted.size)
        val userContent = adapted[0].getJSONArray("content")
        assertTrue(userContent.toString().contains("image_url"))
        assertEquals("assistant", adapted[1].getString("role"))
        assertEquals("user", adapted[2].getString("role"))
        assertTrue(adapted[2].optBoolean("_nexo_observation"))
        assertTrue(adapted[2].getJSONArray("content").toString().contains("image_url"))
    }

    @Test
    fun switchingToNonToolModelDowngradesToolCallsAndToolResultsIntoReadableAssistantContext() {
        val toolCalls = JSONArray().put(
            JSONObject()
                .put("id", "call-1")
                .put("type", "function")
                .put("function", JSONObject().put("name", "write_file").put("arguments", "{\"path\":\"a.txt\"}")),
        ).toString()
        val history = listOf(
            AgentModelClient.ConversationMessage(role = "user", content = "写个文件"),
            AgentModelClient.ConversationMessage(
                role = "assistant",
                content = "马上写入",
                toolCallsJson = toolCalls,
                reasoningContent = "模型A的私有思维链",
                sourceModelKey = "p1:deepseek-r1",
            ),
            AgentModelClient.ConversationMessage(
                role = "tool",
                toolCallId = "call-1",
                content = "{\"ok\":true,\"path\":\"a.txt\"}",
            ),
        )
        val adapted = CrossModelHistoryAdapter.adaptHistoryMessages(
            history = history,
            config = sampleConfig(providerId = "p2", model = "plain-chat-model", supportsTools = false),
            simpleChat = false,
        )

        assertEquals(2, adapted.size)
        assertEquals("user", adapted[0].getString("role"))
        assertEquals("assistant", adapted[1].getString("role"))
        val merged = adapted[1].getString("content")
        assertTrue(merged.contains("马上写入"))
        assertTrue(merged.contains("write_file"))
        assertTrue(merged.contains("a.txt"))
        assertFalse(adapted[1].has("tool_calls"))
        assertFalse(adapted[1].has("reasoning_content"))
    }

    @Test
    fun switchingBetweenModelsStripsForeignReasoningContentWhileKeepingSameModelReasoning() {
        val assistant = AgentModelClient.ConversationMessage(
            role = "assistant",
            content = "最终回答",
            reasoningContent = "隐藏思考过程",
            sourceModelKey = "p1:deepseek-r1",
        )
        val foreignAdapted = CrossModelHistoryAdapter.adaptHistoryMessages(
            history = listOf(assistant),
            config = sampleConfig(providerId = "p2", model = "gpt-5", thinkingEnabled = true),
            simpleChat = false,
        )
        assertEquals(1, foreignAdapted.size)
        assertFalse(foreignAdapted[0].has("reasoning_content"))

        val sameModelAdapted = CrossModelHistoryAdapter.adaptHistoryMessages(
            history = listOf(assistant),
            config = sampleConfig(providerId = "p1", model = "deepseek-r1", thinkingEnabled = true),
            simpleChat = false,
        )
        assertEquals(1, sameModelAdapted.size)
        assertEquals("隐藏思考过程", sameModelAdapted[0].getString("reasoning_content"))
    }

    @Test
    fun dailyCheckinDelayTargetsNext0905Shanghai() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val beforeWindow = ZonedDateTime.of(2026, 12, 13, 8, 5, 0, 0, shanghai)
        assertEquals(60L * 60_000L, MagpieDailyCheckinScheduler.computeInitialDelayMillis(beforeWindow))

        val afterWindow = ZonedDateTime.of(2026, 12, 13, 10, 5, 0, 0, shanghai)
        assertEquals(23L * 60L * 60_000L, MagpieDailyCheckinScheduler.computeInitialDelayMillis(afterWindow))
    }
}
