package io.github.mangi.nexo.agent.model

import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

class MagpieDailyCheckinSchedulerTest {
    @Test
    fun dailyCheckinDelayUsesSuppliedLocalZone() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val beforeWindow = ZonedDateTime.of(2026, 12, 13, 8, 5, 0, 0, shanghai)
        assertEquals(60L * 60_000L, MagpieDailyCheckinScheduler.computeInitialDelayMillis(beforeWindow))

        val newYork = ZoneId.of("America/New_York")
        val beforeDst = ZonedDateTime.of(2026, 3, 7, 10, 5, 0, 0, newYork)
        assertEquals(22L * 60L * 60_000L, MagpieDailyCheckinScheduler.computeInitialDelayMillis(beforeDst))

        val afterWindow = ZonedDateTime.of(2026, 12, 13, 10, 5, 0, 0, shanghai)
        assertEquals(23L * 60L * 60_000L, MagpieDailyCheckinScheduler.computeInitialDelayMillis(afterWindow))
    }
    @org.junit.Test
    fun retriesOnlyFailedOutcomesWithinLimit() {
        org.junit.Assert.assertTrue(shouldRetryCheckins(listOf("claimed", "failed"), 0))
        org.junit.Assert.assertFalse(shouldRetryCheckins(listOf("pending", "action_required"), 0))
        org.junit.Assert.assertFalse(shouldRetryCheckins(listOf("failed"), 3))
    }
}
