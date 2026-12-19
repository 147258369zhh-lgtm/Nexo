package io.github.mangi.nexo.agent.workflow

import io.github.mangi.nexo.fork.tasks.AgentScheduleKind
import java.time.ZoneOffset
import java.time.ZonedDateTime
import org.junit.Assert.*
import org.junit.Test

class NotebookExtractionTest {
    @Test fun invalidDatesAndExpiredExplicitTasksAreNeverRescheduledForTomorrow() {
        val now = ZonedDateTime.parse("2026-02-08T10:00:00Z")
        val result = parseStructuredExtraction(
            """{"tasks":[
                {"title":"first","prompt":"read","schedule":"ONCE","date":"2026-02-08","hour":9,"minute":0},
                {"title":"future","prompt":"read","schedule":"ONCE","date":"2026-02-09","hour":8,"minute":0},
                {"title":"bad","prompt":"read","schedule":"ONCE","date":"2026-02-30","hour":9,"minute":0}
            ]}""",
            emptyList(), ZoneOffset.UTC, now.toInstant().toEpochMilli(),
        )
        val scheduled = result.tasks.single()
        assertEquals("future", scheduled.title)
        val rule = scheduled.copy(hour = 13, minute = 20).scheduleRule(now)
        assertEquals(AgentScheduleKind.ONCE, rule.kind)
        assertEquals(ZonedDateTime.parse("2026-02-09T13:20:00Z").toInstant().toEpochMilli(), rule.startAt)
        assertThrows(IllegalArgumentException::class.java) { scheduled.scheduleRule(now.plusDays(1)) }
    }
}
