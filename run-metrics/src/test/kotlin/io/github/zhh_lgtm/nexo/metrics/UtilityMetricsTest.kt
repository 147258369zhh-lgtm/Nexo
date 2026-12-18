package io.github.zhh_lgtm.nexo.metrics

import java.math.BigDecimal
import org.junit.Assert.*
import org.junit.Test

class UtilityMetricsTest {
    private val price = AgentTokenPrice.create("USD", "2", "8", "0.5")
    private val usage = AgentRequestUsage(inputTokens = 110, outputTokens = 0, uncachedInputTokens = 100,
        cacheReadTokens = 10, cacheWriteTokens = 0, billableOutputTokens = 0)

    @Test fun utilityRequestAndRunUseSameCountersAndFrozenQuote() {
        val run = utilityMetricsSnapshot("title", "p", "m", "", "c", usage, true, 0, 1234, true, price, null)
        val request = run.requests.single()
        assertEquals(1L, run.durationMs)
        assertEquals("c", run.conversationId)
        assertEquals("m", request.name)
        assertEquals(usage, request.usage)
        assertEquals(0L, run.metrics.outputTokens)
        assertEquals(price, request.price)
        val model = MetricModel(run.recordId, 0, "p", "m", request.name, run.metrics, request.price, true)
        val history = estimateCny(listOf(model)) { id, currency ->
            assertEquals(run.recordId, id)
            AgentCnyRate(currency, BigDecimal("7"), "2026-12-01", "fixture")
        }
        assertEquals(0, BigDecimal("0.001435").compareTo(history.amount))
        assertNull(estimateCny(listOf(model)) { _, _ -> null }.amount)
        val rank = computeModelCostRanking({ 7.0 }, listOf(model), mapOf("p" to "Provider")).single()
        assertEquals(0.001435, rank.cnyAmount, 1e-12)
        assertEquals(0.000105, estimateCacheSavingsCny({ 7.0 }, listOf(model)), 1e-12)
    }

    @Test fun failureDoesNotInventUsageOrRates() {
        val run = utilityMetricsSnapshot("", "p", "m", "", "", AgentRequestUsage(), false, 99, 5, false, null, null)
        assertEquals(AgentMetricStatus.FAILED, run.status)
        assertEquals(1L, run.startedAt)
        assertEquals("utility_failed", run.requests.single().failureCode)
        assertFalse(run.requests.single().priceCaptured)
        assertNull(run.metrics.inputTokens)
        assertEquals(0, run.metrics.billingReportedRounds)
    }
}
