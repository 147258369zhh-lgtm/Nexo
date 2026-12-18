package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalRuntimePromptBudgetTest {
    private data class Turn(val role: String, val text: String)

    @Test fun assembledInputSkipsTheSeparateSystemCapAndNeverDropsHistory() {
        val turns = listOf(Turn("system", "记".repeat(1200)), Turn("user", "我的问题"))
        val fit = LocalRuntimePromptBudget.fit(turns, 2048, 256, roleOf = Turn::role, textOf = Turn::text,
            engine = "test", recordId = "local", assembled = true)
        assertEquals(turns, fit.turns)
        assertEquals(0, fit.omittedTurns)
        val failure = assertThrows(AgentModelFailure::class.java) {
            LocalRuntimePromptBudget.fit(listOf(Turn("user", "旧".repeat(1800))) + turns,
                2048, 256, roleOf = Turn::role, textOf = Turn::text, engine = "test", recordId = "local", assembled = true)
        }
        assertEquals("CONTEXT_OVERFLOW", failure.code)
    }

    @Test
    fun postHistorySystemInstructionIsNotDuplicatedAndEachTurnIsCountedOnce() {
        val turns = listOf(Turn("system", "Please answer succinctly."), Turn("user", "Hello 世界 🎨"),
            Turn("system", "Post-history instructions"))
        var reads = 0
        val fitted = LocalRuntimePromptBudget.fit(turns, 4096, 1024, roleOf = Turn::role,
            textOf = { reads++; it.text }, engine = "test", recordId = "fixture")
        assertEquals(turns, fitted.turns)
        assertEquals(turns.size, reads)
        assertEquals(LocalRuntimePromptBudget.estimateInputTokens(turns, Turn::role, Turn::text), fitted.estimatedInputTokens)
    }

    @Test
    fun byteCountMatchesUtf8WithAsciiMultilingualAndUnpairedSurrogates() {
        val cases = listOf("", "ASCII", "中文", "日本語", "é ñ", "🎨🙂", "\uD800x\uDC00")
        cases.forEach { assertEquals(it.toByteArray(Charsets.UTF_8).size, LocalRuntimePromptBudget.utf8Size(it)) }
    }

    @Test
    fun outputWindowAndNewestUserTurnAreReservedWhileOldestHistoryIsDropped() {
        val turns = listOf(
            Turn("system", "规则".repeat(80)),
            Turn("user", "旧问题".repeat(260)),
            Turn("assistant", "旧回答".repeat(260)),
            Turn("user", "当前问题"),
        )

        val fitted = LocalRuntimePromptBudget.fit(
            turns = turns,
            contextWindow = 1_024,
            maxOutputTokens = 512,
            roleOf = Turn::role,
            textOf = Turn::text,
            engine = "test",
            recordId = "fixture",
        )

        assertEquals(listOf("system", "user"), fitted.turns.map(Turn::role))
        assertEquals("当前问题", fitted.turns.last().text)
        assertEquals(2, fitted.omittedTurns)
    }

    @Test
    fun oversizedMandatoryCurrentTurnProducesContextOverflowFailure() {
        val failure = assertThrows(AgentModelFailure::class.java) {
            LocalRuntimePromptBudget.fit(
                turns = listOf(Turn("user", "输入".repeat(2_000))),
                contextWindow = 1_024,
                maxOutputTokens = 512,
                roleOf = Turn::role,
                textOf = Turn::text,
                engine = "test",
                recordId = "fixture",
            )
        }

        assertEquals("CONTEXT_OVERFLOW", failure.code)
    }

    @Test
    fun fourThousandTokenWindowKeepsSeveralNormalChatTurns() {
        val turns = listOf(
            Turn("system", "你是简洁可靠的手机助手。"),
            Turn("user", "请记住项目名是 Nexo。"),
            Turn("assistant", "已记住。"),
            Turn("user", "再记住当前阶段是本地模型优化。"),
            Turn("assistant", "已记录。"),
            Turn("user", "现在总结一下。"),
        )

        val fitted = LocalRuntimePromptBudget.fit(
            turns = turns,
            contextWindow = 4_096,
            maxOutputTokens = 1_024,
            roleOf = Turn::role,
            textOf = Turn::text,
            engine = "test",
            recordId = "fixture",
        )

        assertEquals(0, fitted.omittedTurns)
        assertEquals(turns, fitted.turns)
    }

    @Test
    fun compactionKeepsRecentHistoryBeyondTheSystemPreface() {
        val turns = listOf(
            Turn("system", "系统说明".repeat(420)),
            Turn("user", "第一轮问题".repeat(30)),
            Turn("assistant", "第一轮回答".repeat(30)),
            Turn("user", "第二轮问题".repeat(30)),
            Turn("assistant", "第二轮回答".repeat(30)),
            Turn("user", "当前问题"),
        )

        val fitted = LocalRuntimePromptBudget.fit(
            turns = turns,
            contextWindow = 4_096,
            maxOutputTokens = 1_024,
            roleOf = Turn::role,
            textOf = Turn::text,
            engine = "test",
            recordId = "fixture",
        )

        assertTrue(fitted.turns.size > 2)
        assertEquals("当前问题", fitted.turns.last().text)
        assertTrue(fitted.omittedTurns < 4)
    }

    @Test
    fun emptyCodeFencesAreRemovedButRealFencesArePreserved() {
        val raw = "前言\n```\n```\n```kotlin\nval answer = 42\n```\n```json\n  \n```"

        val visible = LocalRuntimePromptBudget.visibleOutput(raw)

        assertEquals("前言\n```kotlin\nval answer = 42\n```", visible)
        assertTrue(LocalRuntimePromptBudget.visibleOutput("```\n  \n```").isBlank())
        assertFalse(LocalRuntimePromptBudget.visibleOutput("可用答案").contains("```"))
    }

    @Test
    fun nativeContextFullMessageIsMappedToRetryableLoopFailure() {
        val mapped = LocalRuntimePromptBudget.failure(
            engine = "test",
            recordId = "fixture",
            failure = IllegalStateException(
                "Status Code: 8. Message: Max number of tokens reached, the context window is full.",
            ),
        ) as AgentModelFailure

        assertEquals("CONTEXT_OVERFLOW", mapped.code)
        assertFalse(mapped.retryable)
    }
}
