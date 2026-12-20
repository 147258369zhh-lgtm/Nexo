package io.github.mangi.nexo.agent.memory

import io.github.mangi.nexo.agent.model.ConversationMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryCaptureEngineTest {
    @Test fun recentContextSkipsStructuredAndSummaryTurnsBeforeTakingTheLastTwo() {
        val unsupported = listOf(
            ConversationMessage("assistant", "tool request", toolCallsJson = "[]"),
            ConversationMessage("user", "attachment", contentJson = "[]"),
            ConversationMessage("assistant", "summary", contextSummary = true),
            ConversationMessage("tool", "tool output"),
            ConversationMessage("user", " "),
        )
        assertNull(MemoryCaptureEngine.recentContext(unsupported))
        val history = listOf(
            ConversationMessage("assistant", "old"),
            ConversationMessage("user", " first "),
            ConversationMessage("assistant", "a".repeat(300)),
        ) + unsupported
        assertEquals("用户：first\n助手：" + "a".repeat(280), MemoryCaptureEngine.recentContext(history))
    }

    @Test fun decisionInputBoundsCandidatesAndKeepsOriginalTurnSeparate() {
        val entries = (1..17).map {
            MemoryEntry(
                id = "row-$it", scope = "global", layer = "long_term", topic = "topic",
                content = "a".repeat(241), evidence = "", source = "test", fingerprint = "f$it",
                createdAt = 1, updatedAt = 1,
            )
        }
        val payload = MemoryExtractionPrompts.decisionInput("original", entries)
        assertTrue(payload.contains("id=row-16 |"))
        assertFalse(payload.contains("id=row-17 |"))
        assertTrue(payload.contains("content=" + "a".repeat(240)))
        assertFalse(payload.contains("a".repeat(241)))
        assertTrue(payload.endsWith("\n\n【待整理原话】\noriginal"))
        assertEquals("【已有相近记忆】\n（无已有相近记忆）\n\n【待整理原话】\noriginal", MemoryExtractionPrompts.decisionInput("original", emptyList()))
    }
}
