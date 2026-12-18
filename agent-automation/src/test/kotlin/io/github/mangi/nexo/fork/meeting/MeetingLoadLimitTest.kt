package io.github.mangi.nexo.fork.meeting

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class MeetingLoadLimitTest {
    @Test fun limitAdaptsToPressureWithoutDiscardingParticipants() = runBlocking {
        assertEquals(1, MeetingLoadLimit.choose(6, 300L shl 20, 3000L shl 20, true, 8))
        assertEquals(2, MeetingLoadLimit.choose(6, 112L shl 20, 3000L shl 20, false, 8))
        assertEquals(6, MeetingLoadLimit.choose(6, 300L shl 20, 3000L shl 20, false, 8))
        val plan = (1..6).associate { it.toString() to emptyList<String>() }
        var active = 0
        var peak = 0
        val delivered = withTimeout(3_000L) {
            MeetingPlanScheduler.execute<String>(plan, 2) { name, _ ->
                active++
                peak = maxOf(active, peak)
                try { delay(10L); name } finally { active-- }
            }
        }
        assertEquals(2, peak)
        assertEquals(plan.keys.toList(), delivered)
        assertEquals(0, active)
    }
}
