package io.github.mangi.nexo.agent.model

import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalStreamMetricsTest {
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
    fun bridgeKeepsThinkingAndTextSeparateWhenToolMarkerIsInsideThinking() {
        val raw = "A<think>demo<nexo_tool_call>{}</nexo_tool_call></think>B"
        val events = mutableListOf<ProviderEvent>()
        val bridge = LocalModelEventStreamBridge(setOf("web_search"), events::add, nowMs = { 1L })
        raw.chunked(3).forEach(bridge::accept)
        val decoded = LocalTextToolProtocol.decode(raw, setOf("web_search"))
        bridge.finishWithDecoded(decoded)
        val ends = events.filterIsInstance<ProviderEvent.BlockEnd>()
        assertEquals("AB", ends.filter { it.kind == AssistantBlockKind.TEXT }.joinToString("") { it.content })
        assertEquals("demo<nexo_tool_call>{}</nexo_tool_call>",
            ends.filter { it.kind == AssistantBlockKind.THINKING }.joinToString("") { it.content })
        assertTrue(decoded.calls.isEmpty())
        assertEquals("AB", decoded.visibleText)
    }

    @Test
    fun normalizedOutputKeepsTextOnBothSidesOfThinking() {
        val raw = "先说\r\n第一项<think>推理</think>\n\n\n第二项"
        val events = mutableListOf<ProviderEvent>()
        val bridge = LocalModelEventStreamBridge(setOf("search"), events::add, nowMs = { 1L })
        raw.chunked(2).forEach(bridge::accept)
        bridge.finishWithDecoded(LocalTextToolProtocol.decode(raw, setOf("search")))
        val text = events.filterIsInstance<ProviderEvent.BlockEnd>().filter { it.kind == AssistantBlockKind.TEXT }
        assertEquals(listOf(0, 2), text.map { it.index })
        assertEquals(listOf("先说\n第一项", "\n\n第二项"), text.map { it.content })
        assertTrue(text.all { it.replaceContent })
    }

    @Test
    fun bridgeKeepsUnclosedThinkingOutOfFinalAnswer() {
        val raw = "answer<thought>unfinished"
        val events = mutableListOf<ProviderEvent>()
        val bridge = LocalModelEventStreamBridge(emptySet(), events::add, nowMs = { 1L })
        raw.chunked(2).forEach(bridge::accept)
        val decoded = LocalTextToolProtocol.decode(raw, emptySet())
        bridge.finishWithDecoded(decoded)
        assertEquals("answer", decoded.visibleText)
        assertEquals("unfinished", decoded.reasoningText)
        assertTrue(events.filterIsInstance<ProviderEvent.BlockEnd>().any {
            it.kind == AssistantBlockKind.THINKING && it.content == "unfinished"
        })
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
