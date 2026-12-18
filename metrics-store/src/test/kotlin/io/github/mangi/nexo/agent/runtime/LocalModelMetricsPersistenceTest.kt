package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.runtime.LocalModelMetricAggregateRow
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeBackend
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeMetrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class LocalModelMetricsPersistenceTest {
    @Test
    fun sampleIdentityKeepsBothCompleteKeys() {
        val runPrefix = "r".repeat(180)
        val requestPrefix = "q".repeat(180)

        val first = localModelMetricSampleId("$runPrefix-A", "request")
        val second = localModelMetricSampleId("$runPrefix-B", "request")
        val third = localModelMetricSampleId("$runPrefix-A", "request-other")

        assertNotEquals(first, second)
        assertNotEquals(first, third)
        assertEquals(first, localModelMetricSampleId("$runPrefix-A", "request"))
        assertNotEquals(
            localModelMetricSampleId("$requestPrefix-A", "request"),
            localModelMetricSampleId("$requestPrefix-B", "request"),
        )
    }

    @Test
    fun entityMappingPreservesMetricDetailsAndRoundTrips() {
        val sample = LocalModelMetricSample(
            runId = "run",
            requestId = "request",
            providerId = "provider",
            metrics = LocalRuntimeMetrics(
                backend = LocalRuntimeBackend.NPU,
                modelFormat = "litert",
                modelId = "model",
                backendDetail = "backend detail",
                loadMs = 123,
                firstTokenMs = 45,
                observedFirstTokenMs = 56,
                engineFirstTokenMs = 34,
                decodeRateSource = "engine",
                promptTokens = 100,
                generatedTokens = 20,
                tokensPerSecond = 12.5,
                promptCacheHitTokens = 10,
                promptCacheReusedTokens = 15,
                kvCacheUsedTokens = 200,
                kvCacheCapacityTokens = 500,
                contextWindow = 4096,
                prefillMs = 90,
                decodeMs = 60,
                totalMs = 150,
                finishReason = "stop",
                failureCode = null,
                startedAt = 1000,
                completedAt = 1150,
            ),
        )

        val entity = sample.toEntity()

        assertEquals(localModelMetricSampleId("run", "request"), entity.sampleId)
        assertEquals(56L, entity.observedFirstTokenMs)
        assertEquals(34L, entity.engineFirstTokenMs)
        assertEquals("engine", entity.decodeRateSource)
        assertEquals(sample, entity.toSample())
    }

    @Test
    fun aggregateMappingPreservesNullableAndBoundedRates() {
        val summary = LocalModelMetricAggregateRow(
            sampleCount = 4,
            averageLoadMs = 100.0,
            averageFirstTokenMs = null,
            averageTokensPerSecond = 12.0,
            totalPromptTokens = 200,
            totalGeneratedTokens = 40,
            totalCacheHitTokens = 250,
            totalKvUsedTokens = 800,
            totalKvCapacityTokens = 500,
        ).toSummary()

        assertEquals(4L, summary.sampleCount)
        assertEquals(1.0, summary.promptCacheHitRate!!, 0.0)
        assertEquals(1.0, summary.kvCacheUsageRate!!, 0.0)
        assertEquals(null, summary.averageFirstTokenMs)
    }
}
