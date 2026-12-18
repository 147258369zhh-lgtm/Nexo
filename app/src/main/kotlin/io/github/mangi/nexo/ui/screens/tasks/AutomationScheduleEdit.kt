package io.github.mangi.nexo.ui.screens.tasks

import io.github.mangi.nexo.fork.tasks.AgentScheduleKind
import io.github.mangi.nexo.fork.tasks.AgentScheduleRule
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** ONCE uses the stored instant, even when older writers also populated local fields with defaults. */
internal fun AgentScheduleRule.startInTimeZone(): ZonedDateTime =
    Instant.ofEpochMilli(startAt).atZone(ZoneId.of(timeZoneId))

internal fun editedOnceRule(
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
