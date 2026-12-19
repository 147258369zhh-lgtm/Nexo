package io.github.mangi.nexo.agent.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityWindowsTest {
    @Test
    fun interruptedWaitStopsWithoutAnotherScanAndPreservesInterruption() {
        var scans = 0
        try {
            val gone = awaitStableAbsence(
                1_000, 160, 80,
                visibility = { scans++; PackageWindowVisibility.GONE },
                nowMs = { 10L },
                awaitChange = { throw InterruptedException() },
            )
            assertFalse(gone)
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(1, scans)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun unknownWindowRestartsTheStabilityInterval() {
        var now = 0L
        val gone = awaitStableAbsence(
            500, 0, 160,
            visibility = { if (now == 80L) PackageWindowVisibility.UNKNOWN else PackageWindowVisibility.GONE },
            nowMs = { now },
            awaitChange = { now += it },
        )
        assertTrue(gone)
        assertEquals(320L, now)
    }

    @Test
    fun scanThatTimesOutCannotConfirmAbsence() {
        var now = 0L
        val gone = awaitStableAbsence(
            200, 0, 80,
            visibility = {
                if (now > 0) now += 300
                PackageWindowVisibility.GONE
            },
            nowMs = { now },
            awaitChange = { now += it },
        )
        assertFalse(gone)
    }
}
