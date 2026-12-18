package io.github.mangi.nexo.agent.model

import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

class MagpieDailyCheckinSchedulerTest {
    @Test
    fun dailyCheckinDelayTargetsNext0905Shanghai() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val beforeWindow = ZonedDateTime.of(2026, 12, 13, 8, 5, 0, 0, shanghai)
        assertEquals(60L * 60_000L, MagpieDailyCheckinScheduler.computeInitialDelayMillis(beforeWindow))

        val afterWindow = ZonedDateTime.of(2026, 12, 13, 10, 5, 0, 0, shanghai)
        assertEquals(23L * 60L * 60_000L, MagpieDailyCheckinScheduler.computeInitialDelayMillis(afterWindow))
    }
}
