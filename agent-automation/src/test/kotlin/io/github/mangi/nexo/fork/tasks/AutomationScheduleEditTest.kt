package io.github.mangi.nexo.fork.tasks

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class AutomationScheduleEditTest {
    @Test fun unchangedLegacyIntervalIsReusedButDuplicateMustMeetMinimum() {
        val old = AgentScheduleRule(AgentScheduleKind.INTERVAL, 30000L, intervalMinutes = 5L)
        val draft = AutomationScheduleDraft.restore(old, "unused")
        assertSame(old, draft.rule(old, false, 1000L))
        assertThrows(IllegalArgumentException::class.java) { draft.rule(old, true, 1000L) }
    }

    @Test fun dailyCalendarRetainsZoneAndExcludedDays() {
        val day = LocalDate.of(2027, 4, 1)
        val original = AgentScheduleRule(AgentScheduleKind.DAILY, 0, localHour = 8, localMinute = 30,
            timeZoneId = "Asia/Shanghai", calendar = AgentScheduleCalendar(
                explicitDates = linkedSetOf(day.plusDays(2), day), excludedDates = setOf(day)))
        val draft = AutomationScheduleDraft.restore(original, "unused")
        assertEquals("2027-04-01, 2027-04-03", draft.markedDates)
        val edited = draft.rule(original, false, 0)
        assertEquals(original.calendar, edited.calendar)
        assertEquals(original.timeZoneId, edited.timeZoneId)
        val now = day.atStartOfDay(java.time.ZoneId.of(edited.timeZoneId)).toInstant().toEpochMilli()
        val next = day.plusDays(2).atTime(8, 30).atZone(java.time.ZoneId.of(edited.timeZoneId)).toInstant().toEpochMilli()
        assertEquals(listOf(next), edited.previewOccurrences(now))
    }
}
