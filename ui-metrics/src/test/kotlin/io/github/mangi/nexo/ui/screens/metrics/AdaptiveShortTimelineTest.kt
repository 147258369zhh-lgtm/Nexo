package io.github.mangi.nexo.ui.screens.metrics

import io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics
import io.github.zhh_lgtm.nexo.metrics.MetricRun
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveShortTimelineTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val start = LocalDateTime.of(2026, 11, 16, 10, 0).atZone(zone).toInstant().toEpochMilli()

    private fun record(end: Long, id: String = "run") = MetricRun(
        id, id, "owner", "chat", "chat", "chat", "", "", "", start, end, end,
        end - start, "succeeded", 1, 0, AgentRunMetrics(rounds = 1, inputTokens = 100,
            outputTokens = 20, inputReportedRounds = 1, outputReportedRounds = 1),
    )

    @Test fun tenMinuteRunHasMinuteBucketsAndDoesNotInventTokenSamples() {
        val timeline = adaptiveMetricTimeline(listOf(record(start + 10 * 60_000)), zone = zone)
        assertEquals("按分钟", timeline.granularity)
        assertEquals(10, timeline.buckets.size)
        assertEquals(1, timeline.buckets.sumOf { it.runs })
        assertEquals(120L, timeline.buckets.sumOf { it.tokens ?: 0L })
        assertEquals("10:00", timeline.buckets.first().label)
        assertEquals("10:09", timeline.buckets.last().label)
        assertTrue(timeline.buckets.drop(1).all { it.activeWithoutSample && it.tokens == null && it.runs == 0 })
    }

    @Test fun boundaryStartRemainsSelectableWithoutInventingAnotherRun() {
        val later = record(start + 11 * 60_000, "later").copy(startedAt = start + 10 * 60_000)
        val timeline = adaptiveMetricTimeline(listOf(record(start + 10 * 60_000), later), zone = zone)
        assertEquals(11, timeline.buckets.size)
        assertEquals(1, timeline.buckets.last().runs)
        assertEquals("10:10", timeline.buckets.last().label)
        assertEquals(2, timeline.buckets.sumOf { it.runs })
        assertTrue(!metricRunStartedInWindow(record(start + 10 * 60_000), start + 60_000, start + 120_000))
        assertTrue(metricRunStartedInWindow(later, start + 10 * 60_000, start + 11 * 60_000))
        assertTrue(!metricRunStartedInWindow(later, start + 9 * 60_000, start + 10 * 60_000))
    }

    @Test fun longerSessionsUseWiderTimeBuckets() {
        val timeline = adaptiveMetricTimeline(listOf(record(start + 90 * 60_000)), zone = zone)
        assertEquals("每 5 分钟", timeline.granularity)
        assertTrue(timeline.buckets.size in 18..20)
        assertEquals(1, timeline.buckets.sumOf { it.runs })
    }

    @Test
    fun dynamicTrendAxesFrameShortFiveMinuteUsageIntoTenMinuteWindowAndNiceYCeiling() {
        val zone = ZoneId.of("Asia/Shanghai")
        val start = LocalDateTime.of(2026, 12, 7, 14, 0).atZone(zone).toInstant().toEpochMilli()
        val end = start + 5 * 60_000L
        val run = MetricRun(
            "r1", "r1", "conv1", "chat", "chat", "chat", "", "", "",
            start, end, end, end - start, "succeeded", 1, 0,
            AgentRunMetrics(
                rounds = 1,
                inputTokens = 1_820,
                outputTokens = 640,
                inputReportedRounds = 1,
                outputReportedRounds = 1,
            ),
        )
        val rawTimeline = adaptiveMetricTimeline(listOf(run), zone = zone)
        assertEquals(5, rawTimeline.buckets.size)

        val display = padShortDisplayTimeline(rawTimeline)
        assertEquals(10, display.buckets.size)
        assertEquals("10 分钟窗口", dynamicAxisSpanLabel(display.buckets))
        assertEquals(1, display.buckets.sumOf { it.runs })

        assertEquals(2_000L, niceAxisCeiling(1_820L))
        assertEquals(5_000L, niceAxisCeiling(4_300L))
        assertEquals(250L, niceAxisCeiling(210L))
        assertEquals(5L, niceAxisCeiling(5L))
    }
}
