package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection
import io.github.mangi.nexo.agent.skill.SkillContext
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalModelSpeedAndMetricsTest {
    @Test
    fun pureChatLocalPromptIsUltraCompact() {
        val config = ModelConfig(
            providerId = "nexo-local-model-runtime-gguf",
            providerName = "Gemma Local",
            baseUrl = "local://",
            apiKey = "",
            model = "gemma-3-1b",
            systemPrompt = "",
            supportsTools = false,
        )
        val initial = AgentPromptBuilder.buildInitialMessages(
            config = config,
            prompt = "你好",
            images = emptyList(),
            history = emptyList(),
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            roleplayContext = null,
            promptInjection = ResolvedPromptInjection(),
        )
        assertEquals(1, initial.systemCount)
        val systemContent = initial.messages.getJSONObject(0).getString("content")
        assertTrue("Expected compact prompt <= 80 chars, was ${systemContent.length}", systemContent.length <= 80)
    }

    @Test
    fun thinkingStreamSplitterHandlesPartialTagsAcrossChunks() {
        val reasoning = StringBuilder()
        val answer = StringBuilder()
        val splitter = LocalThinkingStreamSplitter { kind, delta ->
            when (kind) {
                AssistantBlockKind.THINKING -> reasoning.append(delta)
                else -> answer.append(delta)
            }
        }
        splitter.accept("你好 <thi")
        splitter.accept("nk>推理中")
        splitter.accept("…</think>正式回答！")
        splitter.finish()

        assertEquals("推理中…", reasoning.toString())
        assertEquals("你好 正式回答！", answer.toString())
    }

    @Test
    fun metricsEstimatorComputesTokensAndDecodeRateCleanly() {
        val text = "量子计算利用量子比特的叠加态加速特定问题求解。"
        val estimated = LocalRuntimeMetricsEstimator.estimateTokens(text)
        assertTrue("Estimated token count should be positive, was $estimated", estimated in 8..30)
        assertEquals(estimated, LocalRuntimeMetricsEstimator.estimateTokens(StringBuilder(text)))
        val rate = LocalRuntimeMetricsEstimator.computeRate(tokens = 60, durationMs = 2_000L)
        assertEquals(30.0, rate ?: 0.0, 0.01)
    }

    @Test
    fun liveTokenEstimateMatchesFullRescanWhileReadingEachCharacterOnce() {
        val output = StringBuilder()
        var reads = 0
        val observed = object : CharSequence by output {
            override fun get(index: Int): Char {
                reads++
                return output[index]
            }
        }
        val estimate = LocalRuntimeMetricsEstimator.AppendOnlyTokenEstimate()
        val chunks = listOf("", " \t", "中文单位", " English ", "\uD83D", "\uDE00", "\n")
        var fullScanReads = 0
        repeat(200) { i ->
            output.append(chunks[i % chunks.size])
            fullScanReads += output.length
            val cjk = output.count { it.code >= 0x4E00 }
            val other = output.count { it.code < 0x4E00 && !it.isWhitespace() }
            val expected = if (output.isBlank()) 0 else (cjk * 0.72 + other * 0.28 + 0.5).roundToInt().coerceAtLeast(1)
            assertEquals(expected, estimate.count(observed))
        }
        assertEquals(output.length, reads)
        assertTrue(fullScanReads > 90 * reads)
    }
}
