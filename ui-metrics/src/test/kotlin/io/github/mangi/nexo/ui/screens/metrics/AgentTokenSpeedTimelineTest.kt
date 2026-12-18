package io.github.mangi.nexo.ui.screens.metrics

import androidx.compose.ui.geometry.Offset
import io.github.zhh_lgtm.nexo.metrics.AgentMetricStatus
import io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics
import io.github.zhh_lgtm.nexo.metrics.MetricModel
import io.github.zhh_lgtm.nexo.metrics.MetricRun
import java.time.LocalDateTime
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTokenSpeedTimelineTest {
    private fun run(
        id: String,
        startedAt: Long,
        durationMs: Long,
        outputTokens: Long?,
    ): MetricRun = MetricRun(
        recordId = id,
        runId = id,
        ownerSession = "owner",
        source = "chat",
        operation = "chat",
        conversationId = "c1",
        roomId = "",
        taskId = "",
        projectId = "",
        startedAt = startedAt,
        completedAt = startedAt + durationMs,
        updatedAt = startedAt + durationMs,
        durationMs = durationMs,
        status = AgentMetricStatus.SUCCEEDED,
        revision = 1,
        omittedTraceSteps = 0,
        metrics = AgentRunMetrics(
            rounds = 1,
            inputTokens = 100L,
            outputTokens = outputTokens,
            billableOutputTokens = outputTokens,
            inputReportedRounds = 1,
            outputReportedRounds = if (outputTokens != null) 1 else 0,
        ),
        providerId = "p1",
        modelId = "m1",
        modelName = "Model",
    )

    @Test
    fun adaptiveTimelineComputesPerBucketAndPeakTokenSpeedPreferringRequestDuration() {
        val zone = ZoneOffset.UTC
        val t0 = LocalDateTime.of(2026, 12, 8, 10, 0).atZone(zone).toInstant().toEpochMilli()
        val t2 = LocalDateTime.of(2026, 12, 8, 10, 2).atZone(zone).toInstant().toEpochMilli()

        // Bucket 0 has two runs: run-1 has 100 tok in 2000ms request duration (50 tok/s, even though run wall duration is 10s),
        // run-2 falls back to run wall duration: 200 tok in 2000ms (100 tok/s). Combined = 300 tok / 4s = 75 tok/s, peak = 100 tok/s.
        val r1 = run("run-1", t0, durationMs = 10_000L, outputTokens = 100L)
        val r2 = run("run-2", t0 + 15_000L, durationMs = 2_000L, outputTokens = 200L)
        // Bucket 2 (minute 10:02) has one run: 90 tok in 3000ms = 30 tok/s. Bucket 1 (minute 10:01) is empty -> null speed.
        val r3 = run("run-3", t2, durationMs = 3_000L, outputTokens = 90L)

        val timeline = adaptiveMetricTimeline(
            records = listOf(r1, r2, r3),
            zone = zone,
            requestDurationByRun = mapOf("run-1" to 2_000L),
        )

        assertTrue(timeline.buckets.size >= 3)
        val b0 = timeline.buckets[0]
        val b1 = timeline.buckets[1]
        val b2 = timeline.buckets[2]

        assertNotNull(b0.tokensPerSec)
        assertEquals(75.0, b0.tokensPerSec!!, 0.01)
        assertEquals(100.0, b0.peakTokensPerSec!!, 0.01)

        assertNull("Empty bucket must not fabricate 0 tok/s", b1.tokensPerSec)
        assertNull(b1.peakTokensPerSec)

        assertEquals(30.0, b2.tokensPerSec!!, 0.01)
        assertEquals(30.0, b2.peakTokensPerSec!!, 0.01)
    }

    @Test
    fun speedAxisCeilingScalesCleanlyAcrossLowAndHighThroughputs() {
        assertEquals(10.0, niceSpeedAxisCeiling(0.0), 0.001)
        assertEquals(4.0, niceSpeedAxisCeiling(3.2), 0.001)
        assertEquals(10.0, niceSpeedAxisCeiling(8.7), 0.001)
        assertEquals(50.0, niceSpeedAxisCeiling(46.8), 0.001)
        assertEquals(120.0, niceSpeedAxisCeiling(112.0), 0.001)
    }

    @Test
    fun adaptiveTimelineAttributesSpecificModelsPerKeyBucket() {
        val zone = ZoneOffset.UTC
        val t0 = LocalDateTime.of(2026, 12, 8, 10, 0).atZone(zone).toInstant().toEpochMilli()
        val r1 = run("run-1", t0, durationMs = 2_000L, outputTokens = 200L)
            .copy(providerId = "p-ds", modelId = "deepseek-chat", modelName = "DeepSeek-V3")
        val r2 = run("run-2", t0 + 10_000L, durationMs = 1_000L, outputTokens = 150L)
            .copy(providerId = "p-gem", modelId = "gemini-2.5-pro", modelName = "Gemini 2.5 Pro")

        val modelsByRun = mapOf(
            "run-1" to listOf(
                MetricModel("run-1", 0, "p-ds", "deepseek-chat", "DeepSeek-V3", r1.metrics),
            ),
            "run-2" to listOf(
                MetricModel("run-2", 0, "p-gem", "gemini-2.5-pro", "Gemini 2.5 Pro", r2.metrics),
            ),
        )

        val timeline = adaptiveMetricTimeline(
            records = listOf(r1, r2),
            zone = zone,
            modelsByRun = modelsByRun,
        )
        val bucket = timeline.buckets.first()
        assertEquals(3_000L, bucket.durationMs)
        assertEquals(2, bucket.models.size)
        assertEquals("DeepSeek-V3", bucket.models[0].displayName)
        assertEquals(100.0, bucket.models[0].tokensPerSec, 0.01)
        assertEquals("Gemini 2.5 Pro", bucket.models[1].displayName)
        assertEquals(150.0, bucket.models[1].tokensPerSec, 0.01)
    }

    @Test
    fun monotoneCubicSegmentsStayWithinBoundsWithoutOvershoot() {
        assertTrue(computeMonotoneCubicSegments(emptyList()).isEmpty())
        assertTrue(computeMonotoneCubicSegments(listOf(Offset(0f, 10f))).isEmpty())

        val pts = listOf(
            Offset(0f, 100f),
            Offset(40f, 10f),
            Offset(80f, 95f),
            Offset(120f, 95f),
            Offset(160f, 20f),
        )
        val segments = computeMonotoneCubicSegments(pts, minY = 0f, maxY = 120f)
        assertEquals(pts.size - 1, segments.size)
        segments.forEachIndexed { idx, seg ->
            assertEquals(pts[idx], seg.p0)
            assertEquals(pts[idx + 1], seg.p1)
            assertTrue("c1.y must stay in bounds", seg.c1.y in 0f..120f)
            assertTrue("c2.y must stay in bounds", seg.c2.y in 0f..120f)
            // Flat segment (idx == 2: y=95 to y=95) must stay completely flat
            if (idx == 2) {
                assertEquals(95f, seg.c1.y, 0.01f)
                assertEquals(95f, seg.c2.y, 0.01f)
            }
        }
    }
}
