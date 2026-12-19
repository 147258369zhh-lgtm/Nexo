package io.github.mangi.nexo.fork.tasks

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** ONCE uses the stored instant, even when older writers also populated local fields with defaults. */
fun AgentScheduleRule.startInTimeZone(): ZonedDateTime =
    Instant.ofEpochMilli(startAt).atZone(ZoneId.of(timeZoneId))

fun editedOnceRule(
    original: AgentScheduleRule?,
    date: LocalDate,
    hour: Int,
    minute: Int,
    now: Long,
): AgentScheduleRule {
    val previous = original?.takeIf { it.kind == AgentScheduleKind.ONCE }
    val local = previous?.startInTimeZone()
    // A round-trip through minute-resolution controls can lose seconds and select a different DST offset.
    if (local != null && local.toLocalDate() == date && local.hour == hour && local.minute == minute) {
        return requireNotNull(previous)
    }
    val zone = original?.let { ZoneId.of(it.timeZoneId) } ?: ZoneId.systemDefault()
    val requested = date.atTime(hour, minute)
    val selected = ZonedDateTime.ofLocal(requested, zone, local?.offset)
    require(selected.toLocalDateTime() == requested) { "该时区不存在此执行时间" }
    val start = selected.toInstant().toEpochMilli()
    require(start > now) { "请选择未来的执行时间" }
    return (previous ?: AgentScheduleRule(AgentScheduleKind.ONCE, start, timeZoneId = zone.id))
        .copy(startAt = start, localHour = hour, localMinute = minute)
}

class AutomationScheduleDraft(
    val scheduleKind: AgentScheduleKind,
    val hour: Int,
    val minute: Int,
    val interval: Int,
    val monthDay: Int,
    val weekdays: Int,
    val dayInterval: Int,
    val dayAnchor: String,
    val dateMode: Int,
    val dateFilter: Int,
    val markedDates: String,
    val excludedDates: String,
    val holidayDates: String,
    val makeupDates: String,
    val date: String,
) {
    private fun parseDates(raw: String): Set<LocalDate> = raw.split(Regex("[,，;；\\s]+")).filter(String::isNotBlank)
        .mapTo(linkedSetOf()) { LocalDate.parse(it) }

    fun rule(originalRule: AgentScheduleRule?, duplicate: Boolean, now: Long): AgentScheduleRule {
        val original = originalRule?.takeUnless { duplicate }
        if (scheduleKind == AgentScheduleKind.ONCE) {
            return editedOnceRule(original, LocalDate.parse(date), hour, minute, now)
        }
        if (scheduleKind == AgentScheduleKind.WEEKLY) require(weekdays != 0) { "每周任务至少选择一个执行日" }
        val previous = original?.takeIf { it.kind == scheduleKind }
        if (previous?.kind == AgentScheduleKind.INTERVAL && previous.intervalMinutes == interval.toLong()) return previous
        return AgentScheduleRule(
            scheduleKind,
            startAt = previous?.startAt ?: now,
            endAt = previous?.endAt,
            intervalMinutes = if (scheduleKind == AgentScheduleKind.INTERVAL) interval.toLong()
                .also { require(it >= 15) { "间隔至少 15 分钟" } } else null,
            localHour = hour, localMinute = minute, weekdaysMask = weekdays,
            timeZoneId = original?.timeZoneId ?: ZoneId.systemDefault().id, monthDay = monthDay,
            calendar = if (scheduleKind == AgentScheduleKind.DAILY) AgentScheduleCalendar(
                intervalDays = dayInterval.takeIf { dateMode == 1 },
                anchorDate = if (dateMode == 1) LocalDate.parse(dayAnchor) else null,
                explicitDates = if (dateMode == 2) parseDates(markedDates).also { require(it.isNotEmpty()) { "至少填写一个执行日" } } else emptySet(),
                excludedDates = parseDates(excludedDates),
                dayType = AgentScheduleDayType.entries[dateFilter],
                workdayDates = if (dateFilter != 0) parseDates(makeupDates) else emptySet(),
                holidayDates = if (dateFilter != 0) parseDates(holidayDates) else emptySet(),
            ) else AgentScheduleCalendar(),
        )
    }

    companion object {
        fun restore(rule: AgentScheduleRule, currentDate: String): AutomationScheduleDraft {
            val local = if (rule.kind == AgentScheduleKind.ONCE) rule.startInTimeZone() else null
            val calendar = rule.calendar
            return AutomationScheduleDraft(
                scheduleKind = rule.kind,
                hour = local?.hour ?: rule.localHour ?: 8,
                minute = local?.minute ?: rule.localMinute ?: 0,
                interval = (rule.intervalMinutes ?: 60).toInt(),
                monthDay = rule.monthDay ?: 1,
                weekdays = rule.weekdaysMask ?: 1,
                dayInterval = calendar.intervalDays ?: 1,
                dayAnchor = calendar.anchorDate?.toString() ?: LocalDate.now().toString(),
                dateMode = when {
                    calendar.explicitDates.isNotEmpty() -> 2
                    calendar.intervalDays != null -> 1
                    else -> 0
                },
                dateFilter = calendar.dayType.ordinal,
                markedDates = calendar.explicitDates.sorted().joinToString(", "),
                excludedDates = calendar.excludedDates.sorted().joinToString(", "),
                holidayDates = calendar.holidayDates.sorted().joinToString(", "),
                makeupDates = calendar.workdayDates.sorted().joinToString(", "),
                date = local?.toLocalDate()?.toString() ?: currentDate,
            )
        }
    }
}

fun AgentScheduleRule.previewOccurrences(now: Long): List<Long> {
    val times = mutableListOf<Long>()
    var cursor = maxOf(now - 1, startAt - 1)
    repeat(3) {
        val next = TaskScheduleCalculator.nextOccurrence(this, cursor)
        if (next != null) {
            times += next
            cursor = next
        }
    }
    return times
}
