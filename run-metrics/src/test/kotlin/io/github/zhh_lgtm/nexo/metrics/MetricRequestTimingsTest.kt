package io.github.zhh_lgtm.nexo.metrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MetricRequestTimingsTest {
    @Test fun attemptsStaySeparateAndTraceIsSortedBySequence() {
        val trace = listOf(
            step(6, 1_400, "assistant", round = 1),
            step(3, 500, "request", round = 1),
            step(0, 0, "request", round = 1),
            step(4, 700, "response", label = "200", round = 1),
            step(1, 100, "response", label = "429", round = 1),
            step(2, 200, "retry", round = 1),
            step(5, 900, "first_text", round = 1),
        )

        val timings = MetricRequestTimings.from(trace)
        assertEquals(2, timings.size)
        assertEquals(0L, timings[0].sequence)
        assertEquals(429, timings[0].httpCode)
        assertEquals(100L, timings[0].responseMs)
        assertNull(timings[0].firstTextMs)
        assertNull(timings[0].totalMs)
        assertEquals(3L, timings[1].sequence)
        assertEquals(200, timings[1].httpCode)
        assertEquals(200L, timings[1].responseMs)
        assertEquals(400L, timings[1].firstTextMs)
        assertEquals(900L, timings[1].totalMs)
    }

    @Test fun matchingUsesRoundAndNegativeElapsedDeltasRemainUnknown() {
        val timings = MetricRequestTimings.from(listOf(
            step(0, 100, "request", round = 2),
            step(1, 90, "response", label = "bad", round = 1),
            step(2, 80, "first_text", round = 2),
            step(3, 120, "assistant", round = 1),
            step(4, 130, "model", round = null),
            step(5, 140, "assistant", round = 2),
        ))

        assertEquals(1, timings.size)
        assertNull(timings.single().httpCode)
        assertNull(timings.single().responseMs)
        assertNull(timings.single().firstTextMs)
        assertNull(timings.single().totalMs)
    }

    private fun step(
        sequence: Long,
        elapsed: Long,
        kind: String,
        label: String = "",
        round: Int? = null,
    ) = MetricTrace("run", sequence, elapsed, kind, round, label, success = null)
}
