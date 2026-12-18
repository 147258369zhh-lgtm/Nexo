package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentLegacyConversationProjection
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentConversationCodecTest {
    @Test
    fun explicitSensitivitySurvivesCheckpointAndRehydrationWithoutChangingLegacyMessages() {
        for (flag in listOf(true, null)) {
            val receipt = ConversationMessage(
                role = "tool", toolCallId = "t", content = "fixture", boundarySensitive = flag,
            )
            val stored = AgentConversationCodec.encodeConversationCheckpoint(listOf(receipt))
            val restored = AgentConversationCodec.decodeTranscript(stored).single()
            assertEquals(receipt, restored)
            val projected = AgentConversationCodec.toJsonObject(restored)
            assertEquals(flag != null, projected.has(AgentConversationCodec.TOOL_BOUNDARY_SENSITIVE))
            assertEquals(receipt, AgentConversationCodec.fromJsonObject(projected))
        }
    }

    @Test
    fun pluginSourcesSurviveRuntimeAndDurableHistoryRoundTrips() {
        val original = ConversationMessage(
            role = "user", content = "fixture", messageId = "user-plugin", sourcePluginIds = setOf("fixture.plugin"),
            sourcePluginRequestIds = setOf("00000000-0000-4000-8000-000000000001"),
        )
        val captured = AgentConversationCodec.durableMessage(AgentConversationCodec.toJsonObject(original))
        val restored = AgentConversationCodec.decodeTranscript(
            AgentConversationCodec.encodeTranscriptForStorage(listOf(captured)),
        ).single()
        assertEquals(original, restored)
        val legacy = AgentConversationCodec.decodeTranscript("""[{"role":"user","content":"fixture"}]""").single()
        assertTrue(legacy.sourcePluginIds.isEmpty())
        val projected = OpenAiRequestMessages.forChatCompletions(JSONArray().put(AgentConversationCodec.toJsonObject(original)))
        assertFalse(projected.getJSONObject(0).has(AgentConversationCodec.PLUGIN_SOURCES))
        assertFalse(projected.getJSONObject(0).has(AgentConversationCodec.PLUGIN_SOURCE_REQUESTS))
    }

    @Test
    fun toolRoundTripPreservesReasoningContentForCompatibleProviders() {
        val assistant = JSONObject()
            .put("role", "assistant")
            .put("content", JSONObject.NULL)
            .put("reasoning_content", "先分析工具参数")
            .put(
                "tool_calls",
                JSONArray().put(
                    JSONObject()
                        .put("id", "call-1")
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", "device_info")
                                .put("arguments", "{}")
                        )
                )
            )

        val durable = AgentConversationCodec.durableMessage(assistant)
        val replayed = AgentConversationCodec.toJsonObject(durable)

        assertEquals("先分析工具参数", replayed.getString("reasoning_content"))
        assertEquals("call-1", replayed.getJSONArray("tool_calls").getJSONObject(0).getString("id"))
    }

    @Test
    fun durableImageObservationNeverPersistsBase64Payload() {
        val message = AgentConversationCodec.durableUserMessage(
            text = "屏幕观察",
            images = listOf(
                AgentToolProtocol.ModelImage(
                    reference = "data:image/png;base64,${"A".repeat(20_000)}",
                    mimeType = "image/png",
                    bytes = 15_000,
                )
            ),
        )

        assertFalse(message.contentJson.contains("base64"))
        assertTrue(message.contentJson.contains("未写入持久会话"))
    }

    @Test
    fun ipcTranscriptHasHardBudgetAndNeverStartsWithOrphanToolResult() {
        val messages = buildList {
            repeat(20) { index ->
                add(
                    ConversationMessage(
                        role = "assistant",
                        content = "回答-$index-${"x".repeat(20_000)}",
                    )
                )
                add(
                    ConversationMessage(
                        role = "tool",
                        toolCallId = "call-$index",
                        content = "结果-${"y".repeat(20_000)}",
                    )
                )
            }
            add(ConversationMessage(role = "assistant", content = "最终答案"))
        }

        val encoded = AgentLegacyConversationProjection.encode(messages, AgentLegacyConversationProjection.DIRECT_CHARS)
        val decoded = AgentConversationCodec.decodeTranscript(encoded)

        assertTrue(encoded.length <= AgentLegacyConversationProjection.DIRECT_CHARS)
        assertTrue(decoded.isNotEmpty())
        assertFalse(decoded.first().role == "tool")
        assertTrue(decoded.first().content.contains("容量上限已压缩"))
        assertTrue(decoded.last().content.contains("最终答案"))
    }

    @Test
    fun conversationCheckpointPreservesEveryMessageBeyondLegacyBudget() {
        val messages = buildList {
            repeat(20) { index ->
                add(
                    ConversationMessage(
                        role = "assistant",
                        content = "回答-$index-${"x".repeat(20_000)}",
                    )
                )
            }
            add(ConversationMessage(role = "user", content = "继续处理最新任务"))
        }

        val encoded = AgentConversationCodec.encodeConversationCheckpoint(messages)
        val decoded = AgentConversationCodec.decodeTranscript(encoded)

        assertTrue(encoded.length > 96_000)
        assertEquals(messages, decoded)
        assertEquals("继续处理最新任务", decoded.last().content)
    }

    @Test
    fun responsesOutputItemsStayInMemoryAndNeverEnterStableTranscript() {
        val source = JSONObject().put("role", "assistant").put("content", "完成")
        ResponsesEphemeralState.attachOutputItems(
            source,
            JSONArray().put(
                JSONObject()
                    .put("type", "reasoning")
                    .put("encrypted_content", "opaque-secret"),
            ),
        )
        val history = AgentConversationCodec.assistantHistoryMessage(source, emptyList())
        assertTrue(ResponsesEphemeralState.outputItems(history) != null)

        val stable = AgentConversationCodec.durableMessage(history)
        val encoded = AgentConversationCodec.encodeTranscriptForStorage(listOf(stable))
        assertFalse(encoded.contains("opaque-secret"))
        assertFalse(encoded.contains("_nexo_responses_output_items"))
    }
}
