package io.github.mangi.nexo.fork.tasks

import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskScheduleCalculatorTest {
    @Test
    fun terminalStatesCannotRestart() {
        AgentTaskState.entries.filter { it.terminal }.forEach { terminal ->
            AgentTaskState.entries.forEach { target ->
                assertFalse("$terminal must not transition to $target", terminal.canTransitionTo(target))
            }
        }
        assertTrue(AgentTaskState.WAITING_INPUT.canTransitionTo(AgentTaskState.RUNNING))
    }

    @Test
    fun intervalSchedulesFromInclusiveStartAndAdvanceExclusively() {
        val start = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        val rule = AgentScheduleRule(
            kind = AgentScheduleKind.INTERVAL,
            startAt = start,
            intervalMinutes = 15,
            timeZoneId = "UTC",
        )

        assertEquals(start, TaskScheduleCalculator.nextOccurrence(rule, start - 1))
        assertEquals(start + 15 * 60_000L, TaskScheduleCalculator.nextOccurrence(rule, start))
        assertEquals(start + 45 * 60_000L, TaskScheduleCalculator.nextOccurrence(rule, start + 30 * 60_000L))
    }

    @Test
    fun weeklyScheduleUsesMondayBitAndConfiguredZone() {
        val start = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        val rule = AgentScheduleRule(
            kind = AgentScheduleKind.WEEKLY,
            startAt = start,
            localHour = 9,
            localMinute = 30,
            weekdaysMask = 1,
            timeZoneId = "Asia/Shanghai",
        )

        val next = TaskScheduleCalculator.nextOccurrence(rule, start)

        assertEquals(Instant.parse("2026-01-05T01:30:00Z").toEpochMilli(), next)
    }

    @Test
    fun dstGapMovesForwardByTheZoneOffsetTransition() {
        val start = Instant.parse("2026-03-01T00:00:00Z").toEpochMilli()
        val rule = AgentScheduleRule(
            kind = AgentScheduleKind.DAILY,
            startAt = start,
            localHour = 2,
            localMinute = 30,
            timeZoneId = "America/New_York",
        )
        val after = Instant.parse("2026-03-08T00:00:00Z").toEpochMilli()

        assertEquals(
            Instant.parse("2026-03-08T07:30:00Z").toEpochMilli(),
            TaskScheduleCalculator.nextOccurrence(rule, after),
        )
    }

    @Test
    fun dstOverlapUsesTheEarlierOffset() {
        val start = Instant.parse("2026-10-31T00:00:00Z").toEpochMilli()
        val rule = AgentScheduleRule(
            kind = AgentScheduleKind.DAILY,
            startAt = start,
            localHour = 1,
            localMinute = 30,
            timeZoneId = "America/New_York",
        )
        val after = Instant.parse("2026-11-01T00:00:00Z").toEpochMilli()

        assertEquals(
            Instant.parse("2026-11-01T05:30:00Z").toEpochMilli(),
            TaskScheduleCalculator.nextOccurrence(rule, after),
        )
    }

    @Test
    fun missedRunPoliciesHaveDistinctOutcomes() {
        val start = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        val now = Instant.parse("2026-01-05T12:00:00Z").toEpochMilli()
        val rule = AgentScheduleRule(
            kind = AgentScheduleKind.DAILY,
            startAt = start,
            localHour = 8,
            localMinute = 0,
            timeZoneId = "UTC",
        )

        val runOnce = TaskScheduleCalculator.decideAfter(
            rule,
            lastScheduledFor = null,
            now = now,
            missedRunPolicy = MissedRunPolicy.RUN_ONCE,
        )
        assertEquals(Instant.parse("2026-01-01T08:00:00Z").toEpochMilli(), (runOnce as MissedRunDecision.RunNow).scheduledFor)
        assertEquals(Instant.parse("2026-01-06T08:00:00Z").toEpochMilli(), runOnce.nextScheduledFor)

        val skip = TaskScheduleCalculator.decideAfter(rule, null, now, MissedRunPolicy.SKIP)
        assertEquals(Instant.parse("2026-01-06T08:00:00Z").toEpochMilli(), (skip as MissedRunDecision.Scheduled).scheduledFor)

        val ask = TaskScheduleCalculator.decideAfter(rule, null, now, MissedRunPolicy.ASK_USER)
        assertEquals(Instant.parse("2026-01-01T08:00:00Z").toEpochMilli(), (ask as MissedRunDecision.AskUser).scheduledFor)
    }

    @Test
    fun endTimeExhaustsRecurringSchedule() {
        val start = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        val rule = AgentScheduleRule(
            kind = AgentScheduleKind.DAILY,
            startAt = start,
            endAt = Instant.parse("2026-01-02T23:59:59Z").toEpochMilli(),
            localHour = 8,
            localMinute = 0,
            timeZoneId = "UTC",
        )

        val after = Instant.parse("2026-01-02T08:00:00Z").toEpochMilli()
        assertNull(TaskScheduleCalculator.nextOccurrence(rule, after))
    }

    @Test
    fun everyPolicyQueuesExactAndSlightlyDelayedOccurrences() {
        val slot = instant("2026-01-01T08:00:00Z")
        val rule = AgentScheduleRule(AgentScheduleKind.ONCE, slot)
        MissedRunPolicy.entries.forEach { policy ->
            assertEquals(MissedRunDecision.Scheduled(slot), TaskScheduleCalculator.decideAfter(rule, null, slot - 1, policy))
            assertEquals(MissedRunDecision.RunNow(slot, null), TaskScheduleCalculator.decideAfter(rule, null, slot, policy))
            assertEquals(
                MissedRunDecision.RunNow(slot, null),
                TaskScheduleCalculator.decideAfter(rule, null, slot + TaskScheduleCalculator.ON_TIME_GRACE_MILLIS, policy),
            )
        }
        val late = slot + TaskScheduleCalculator.ON_TIME_GRACE_MILLIS + 1
        assertEquals(MissedRunDecision.AskUser(slot), TaskScheduleCalculator.decideAfter(rule, null, late, MissedRunPolicy.ASK_USER))
        assertEquals(MissedRunDecision.Exhausted, TaskScheduleCalculator.decideAfter(rule, null, late, MissedRunPolicy.SKIP))
    }

    @Test
    fun currentSlotTakesPriorityAndPersistedCursorDoesNotCatchUpBeforeFirstArmedSlot() {
        val rule = daily()
        val current = instant("2026-01-05T08:00:00Z")
        val tomorrow = instant("2026-01-06T08:00:00Z")
        MissedRunPolicy.entries.forEach { policy ->
            assertEquals(MissedRunDecision.RunNow(current, tomorrow), TaskScheduleCalculator.decideAfter(rule, null, current, policy))
        }
        assertEquals(
            MissedRunDecision.AskUser(current),
            TaskScheduleCalculator.decideAfter(rule, null, current + 120_000, MissedRunPolicy.ASK_USER, nextRunAt = current),
        )
        assertEquals(
            MissedRunDecision.Scheduled(tomorrow),
            TaskScheduleCalculator.decideAfter(rule, current, current + 30_000, MissedRunPolicy.RUN_ONCE, nextRunAt = current),
        )
    }

    @Test
    fun dayIntervalKeepsItsAnchorAndLocalHourAcrossDst() {
        val rule = daily(AgentScheduleCalendar(intervalDays = 3, anchorDate = date("2026-03-05"))).copy(
            startAt = instant("2026-03-06T00:00:00Z"), timeZoneId = "America/New_York",
        )
        val first = instant("2026-03-08T12:00:00Z")
        assertEquals(first, TaskScheduleCalculator.nextOccurrence(rule, rule.startAt - 1))
        assertEquals(instant("2026-03-11T12:00:00Z"), TaskScheduleCalculator.nextOccurrence(rule, first))
    }

    @Test
    fun explicitDatesIntersectWithExclusionsIntervalAndBounds() {
        val rule = daily(AgentScheduleCalendar(
            intervalDays = 2,
            anchorDate = date("2026-01-01"),
            explicitDates = setOf(date("2026-01-03"), date("2026-01-04"), date("2026-03-02"), date("2026-03-04")),
            excludedDates = setOf(date("2026-01-03")),
        )).copy(endAt = instant("2026-03-02T08:00:00Z"))
        val first = instant("2026-03-02T08:00:00Z")
        assertEquals(first, TaskScheduleCalculator.nextOccurrence(rule, rule.startAt - 1))
        assertNull(TaskScheduleCalculator.nextOccurrence(rule, first))
    }

    @Test
    fun workdayAndHolidayUseOfflineOverridesAndExclusionWins() {
        val saturday = date("2026-01-03")
        val friday = date("2026-01-02")
        val calendar = AgentScheduleCalendar(
            dayType = AgentScheduleDayType.WORKDAY, workdayDates = setOf(saturday), holidayDates = setOf(friday),
        )
        val workday = daily(calendar)
        val after = instant("2026-01-01T08:00:00Z")
        assertEquals(instant("2026-01-03T08:00:00Z"), TaskScheduleCalculator.nextOccurrence(workday, after))
        val excluded = daily(calendar.copy(excludedDates = setOf(saturday)))
        assertEquals(instant("2026-01-05T08:00:00Z"), TaskScheduleCalculator.nextOccurrence(excluded, after))
        val holiday = daily(calendar.copy(dayType = AgentScheduleDayType.HOLIDAY))
        val fridaySlot = instant("2026-01-02T08:00:00Z")
        assertEquals(fridaySlot, TaskScheduleCalculator.nextOccurrence(holiday, after))
        assertEquals(instant("2026-01-04T08:00:00Z"), TaskScheduleCalculator.nextOccurrence(holiday, fridaySlot))
    }

    @Test
    fun fixedWeekendIntervalWithWorkdayPolicySearchesOnlyOverrides() {
        val calendar = AgentScheduleCalendar(
            intervalDays = 7, anchorDate = date("2026-01-03"), dayType = AgentScheduleDayType.WORKDAY,
        )
        val rule = daily(calendar)
        assertNull(TaskScheduleCalculator.nextOccurrence(rule, rule.startAt - 1))
        val withOverride = daily(calendar.copy(workdayDates = setOf(date("2026-12-26"), date("2026-01-04"))))
        assertEquals(instant("2026-12-26T08:00:00Z"), TaskScheduleCalculator.nextOccurrence(withOverride, rule.startAt - 1))
    }

    @Test
    fun calendarEncodingPreservesTypedFieldsAndLegacyDefault() {
        val calendar = AgentScheduleCalendar(
            intervalDays = 2, anchorDate = date("2026-01-01"), explicitDates = setOf(date("2026-01-05"), date("2026-01-03")),
            excludedDates = setOf(date("2026-01-05")), dayType = AgentScheduleDayType.HOLIDAY,
            workdayDates = setOf(date("2026-01-03")), holidayDates = setOf(date("2026-01-02")),
        )
        assertEquals(calendar, AgentScheduleCalendar.fromJson(calendar.toJson()))
        assertEquals("{}", AgentScheduleCalendar().toJson())
        assertEquals(AgentScheduleCalendar(), AgentScheduleCalendar.fromJson("{}"))
    }

    private fun daily(calendar: AgentScheduleCalendar = AgentScheduleCalendar()) = AgentScheduleRule(
        AgentScheduleKind.DAILY, instant("2026-01-01T00:00:00Z"), localHour = 8, localMinute = 0, calendar = calendar,
    )

    private fun instant(value: String): Long = Instant.parse(value).toEpochMilli()
    private fun date(value: String): LocalDate = LocalDate.parse(value)
}
