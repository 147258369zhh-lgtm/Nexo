package io.github.mangi.nexo.ui.screens.metrics

import io.github.zhh_lgtm.nexo.metrics.AgentMetricStatus
import io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics
import io.github.zhh_lgtm.nexo.metrics.MetricModel
import io.github.zhh_lgtm.nexo.metrics.MetricOverview
import io.github.zhh_lgtm.nexo.metrics.MetricRun
import io.github.mangi.nexo.agent.runtime.*
import io.github.mangi.nexo.data.model.CustomProviderSetting
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class AgentMetricsProjectionTest {
    @Test fun builtinLocalProvidersAreClassifiedAndDisplayedAsLocal() {
        val providers = listOf(
            "nexo-local-model-runtime-builtin" to "本地模型 · LiteRT-LM",
            "nexo-local-model-runtime-gguf" to "本地模型 · GGUF",
            "nexo-local-model-runtime-mnn" to "本地模型 · MNN",
        )
        providers.forEach { (id, label) ->
            assertTrue(isBuiltInLocalMetricProvider(id))
            assertEquals(label, metricProviderDisplayName(id, mapOf(id to "在线模型服务商")))
        }
        assertFalse(isBuiltInLocalMetricProvider("openai-compatible"))
        assertEquals("在线模型服务商", metricProviderDisplayName("openai-compatible", mapOf("openai-compatible" to "在线模型服务商")))
    }

    @Test fun allConfiguredStationsAreSelectableWithoutAnyRunHistory() {
        val stations = (1..6).map {
            CustomProviderSetting("station-$it", "Station", "https://station-$it.example/v1", apiKey = "test-only",
                sortOrder = it, isEnabled = it != 1)
        }
        val configured = configuredRelayStations(stations + stations.first().copy(id = "missing-key", apiKey = ""))
        assertEquals(listOf("station-2", "station-3", "station-4", "station-5", "station-6", "station-1"), configured.map { it.id })
    }

    @Test fun providerProjectionUsesItsLedgerWithoutLeakingAnotherProvidersUsage() {
        val today = LocalDate.of(2026, 11, 21)
        val now = today.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val record = MetricRun("run", "run", "", "legacy", "", "", "", "", "",
            now, now, now, 0, AgentMetricStatus.SUCCEEDED, 0, 0, AgentRunMetrics(inputTokens = 30))
        val a = MetricModel("run", 0, "station-a", "shared-model", "Shared", AgentRunMetrics(inputTokens = 10))
        val b = a.copy(index = 1, providerId = "station-b", metrics = AgentRunMetrics(inputTokens = 20))
        val ledger = listOf(MetricOverview(record, listOf(a, b), emptyList()))
        val filters = MetricScreenFilters(null, null, "station-b", null, 0, today)
        val result = projectMetricScreen(ledger, filters)
        assertEquals(listOf("station-a", "station-b"), result.providers)
        assertEquals(listOf(record), result.filtered)
        assertEquals(listOf(b), result.modelsByRun.getValue("run"))
        assertEquals(listOf(b.metrics), result.usages)
        assertNull(result.approvalUsages)
        assertTrue(projectMetricScreen(ledger, filters.copy(provider = "station-c")).filtered.isEmpty())
        assertTrue(projectMetricScreen(ledger, filters.copy(today = today.plusDays(1))).filtered.isEmpty())
    }

    @Test fun adaptiveYAxisSwitchesToSqrtOnExtremeSpikeAndKeepsLinearOtherwise() {
        val linear = computeAdaptiveYAxisScale(listOf(4_000L, 8_000L, 12_000L))
        assertFalse(linear.nonLinearSqrt)
        assertEquals(12_000L, linear.ceiling)
        assertEquals(6_000L, linear.midValue)
        assertEquals(0.5f, linear.fraction(6_000L), 0.01f)

        val spiked = computeAdaptiveYAxisScale(listOf(5_000L, 8_000L, 10_000L, 1_000_000L))
        assertTrue(spiked.nonLinearSqrt)
        assertEquals(1_000_000L, spiked.ceiling)
        assertEquals(250_000L, spiked.midValue)
        assertEquals(0.5f, spiked.fraction(250_000L), 0.01f)
        assertTrue(spiked.fraction(10_000L) >= 0.09f)
    }

    @Test fun compactActiveTimelineTrimsDeadZeroGapsAndPreservesTotalTokenFallback() {
        val start = java.time.LocalDateTime.of(2026, 12, 7, 9, 0)
        val buckets = (0 until 16).map { i ->
            val active = i == 0 || i == 15
            MetricTimelineBucket(
                start = start.plusMinutes(i * 30L),
                endExclusive = start.plusMinutes((i + 1) * 30L),
                runs = if (active) 1 else 0,
                input = null,
                output = null,
                tokens = if (active) 4_200L else null,
                incomplete = false,
            )
        }
        assertEquals(4_200L, bucketPlottedTokenTotal(buckets.first()))
        val compacted = compactActiveTimeline(MetricTimeline("每 30 分钟", buckets))
        assertTrue(compacted.buckets.size < buckets.size)
        assertEquals(2, compacted.buckets.count { it.runs > 0 })
    }
}
