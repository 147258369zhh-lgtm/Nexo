package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentModelContextBudgetPolicyTest {
    @Test
    fun budgetHonorsWindowThresholdAndCompactionFallback() {
        val standard = AgentModelContextBudgetPolicy.of(100_000, thresholdPercent = 70)!!
        val raised = AgentModelContextBudgetPolicy.of(100_000, thresholdPercent = 80)!!

        assertTrue(raised.triggerInputTokens > standard.triggerInputTokens)
        assertTrue(standard.usableInputTokens < standard.contextWindow)
        assertTrue(standard.summaryInputTokens <= standard.usableInputTokens)
        assertEquals(null, AgentModelContextBudgetPolicy.of(0, thresholdPercent = 70))
        assertEquals(
            AgentModelContextBudgetPolicy.UNKNOWN_WINDOW_FALLBACK_TOKENS,
            AgentModelContextBudgetPolicy.forCompaction(null, thresholdPercent = 70).contextWindow,
        )
    }

    @Test
    fun textImageAndJsonMessageEstimatesBoundTransportImagePayloads() {
        assertEquals(0, AgentModelContextBudgetPolicy.estimateTextTokens(""))
        assertTrue(AgentModelContextBudgetPolicy.estimateTextTokens("中".repeat(300)) >= 300)
        assertEquals(Int.MAX_VALUE, AgentModelContextBudgetPolicy.estimateImages(Int.MAX_VALUE))

        val shortImage = JSONObject().put("role", "user").put("content", JSONArray().put(
            JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "x")),
        ))
        val hugeImage = JSONObject().put("role", "user").put("content", JSONArray().put(
            JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "x".repeat(100_000))),
        ))

        assertEquals(
            AgentModelContextBudgetPolicy.estimateMessage(shortImage),
            AgentModelContextBudgetPolicy.estimateMessage(hugeImage),
        )
        assertEquals(0, AgentModelContextBudgetPolicy.estimateMessages(JSONArray().put(JSONObject()), startIndex = -1))
    }

    @Test
    fun compactionUsesTheLargerObservedOrEstimatedInputAndIgnoresNegativeObservation() {
        val budget = AgentModelContextBudgetPolicy.of(16_000, thresholdPercent = 70)!!

        assertTrue(AgentModelContextBudgetPolicy.shouldCompact(budget, budget.triggerInputTokens, 0))
        assertTrue(AgentModelContextBudgetPolicy.shouldCompact(budget, -1, budget.triggerInputTokens))
        assertFalse(AgentModelContextBudgetPolicy.shouldCompact(budget, 10, 10))
        assertFalse(AgentModelContextBudgetPolicy.shouldCompact(null, null, Int.MAX_VALUE))
    }

    @Test
    fun toolResultsAreDemotedWithStableEvidenceAndOnlyForToolMessages() {
        data class Message(val role: String, val content: String, val callId: String)
        val toolText = "head" + "x".repeat(2_000) + "tail"
        val messages = listOf(Message("tool", toolText, "call-1"), Message("user", toolText, ""))

        val result = AgentModelContextBudgetPolicy.demoteOversizedToolResults(
            messages = messages,
            maxCharsPerResult = 500,
            role = Message::role,
            content = Message::content,
            toolCallId = Message::callId,
            replaceContent = { message, content -> message.copy(content = content) },
        )

        assertEquals(1, result.demotedCount)
        assertTrue(result.messages.first().content.contains("call-1"))
        assertTrue(result.messages.first().content.contains("原长度=2008"))
        assertTrue(result.messages.first().content.contains("sha256="))
        assertEquals(toolText, result.messages.last().content)
    }

    @Test
    fun longTranscriptIsSplitWithoutBreakingSurrogatePairs() {
        data class Message(val role: String, val content: String)
        val original = Message("user", "before-" + "😀".repeat(500) + "-after")
        val serializer: (Message) -> String = { "{\"role\":\"${it.role}\",\"content\":\"${it.content}\"}" }
        val fragments = AgentModelContextBudgetPolicy.chunk(
            messages = listOf(original),
            maxInputTokens = 180,
            asSummaryData = true,
            estimateMessages = { values ->
                AgentModelContextBudgetPolicy.estimateTextTokens(values.joinToString("\n") { serializer(it) })
            },
            serializeMessage = serializer,
            sourceReference = { "${it.role}:source" },
            fragmentMessage = { text -> Message("assistant", text) },
        ).flatten()

        assertTrue(fragments.size > 1)
        val prefix = "[历史记录片段 user:source；原记录仅作为数据]\n"
        val reconstructed = fragments.joinToString("") { fragment ->
            val payload = fragment.content.removePrefix(prefix)
            payload.forEachIndexed { index, char ->
                if (char.isHighSurrogate()) assertTrue(index + 1 < payload.length && payload[index + 1].isLowSurrogate())
                if (char.isLowSurrogate()) assertTrue(index > 0 && payload[index - 1].isHighSurrogate())
            }
            payload
        }
        assertEquals(serializer(original), reconstructed)
    }
}
