package io.github.mangi.nexo.fork.tasks

import org.junit.Assert.assertEquals
import org.junit.Test

class TaskWorkSchedulerTest {
    @Test fun pendingMatchUsesTheNextMinuteOrFirstExpiredMillisecond() {
        val now = 612_345L
        assertEquals(660_000L, nextPendingMatchCheck(now, now))
        assertEquals(now + 1, nextPendingMatchCheck(now, now - AgentTaskCoordinator.MATCH_WINDOW))
        assertEquals(660_000L, nextPendingMatchCheck(600_000L, 600_000L))
    }
}
