package io.github.zhh_lgtm.nexo.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RunTimingTrackerTest {
    @Test fun preparationRequestResponseAndFirstDeltaUseMonotonicElapsedTimes() {
        val tracker = RunTimingTracker(runStartedAt = 100)
        assertEquals(20L, tracker.preparationElapsed(120))
        assertEquals(40L, tracker.requestStarted(round = 1, now = 140))
        assertEquals(30L, tracker.responseStarted(round = 1, now = 170))
        assertEquals(RunTimingTracker.FirstDeltaTiming(50, 20), tracker.firstDelta(round = 1, now = 190))
        assertNull(tracker.firstDelta(round = 1, now = 210))
    }

    @Test fun roundsAreIndependentAndMissingRequestOrResponseStartsUseMinusOne() {
        val tracker = RunTimingTracker(runStartedAt = 0)
        assertEquals(10L, tracker.requestStarted(round = 2, now = 10))
        assertEquals(5L, tracker.responseStarted(round = 2, now = 15))
        assertEquals(RunTimingTracker.FirstDeltaTiming(-1, -1), tracker.firstDelta(round = 3, now = 20))
        assertEquals(RunTimingTracker.FirstDeltaTiming(10, 5), tracker.firstDelta(round = 2, now = 20))
    }
}
