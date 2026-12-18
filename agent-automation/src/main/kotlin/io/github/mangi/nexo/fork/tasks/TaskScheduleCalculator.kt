package io.github.mangi.nexo.fork.tasks

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

enum class AgentScheduleKind {
    ONCE,
    INTERVAL,
    DAILY,
    WEEKLY,
    MONTHLY,
}

enum class MissedRunPolicy {
    SKIP,
    RUN_ONCE,
    ASK_USER,
}

@Serializable
enum class AgentScheduleDayType { ANY, WORKDAY, HOLIDAY }

/** Local dates in the rule's time zone. Weekdays/weekends are defaults, not an official calendar. */
data class AgentScheduleCalendar(
    val intervalDays: Int? = null,
    val anchorDate: LocalDate? = null,
    val explicitDates: Set<LocalDate> = emptySet(),
    val excludedDates: Set<LocalDate> = emptySet(),
    val dayType: AgentScheduleDayType = AgentScheduleDayType.ANY,
    val workdayDates: Set<LocalDate> = emptySet(),
    val holidayDates: Set<LocalDate> = emptySet(),
) {
    init {
        require(intervalDays == null || intervalDays > 0) { "intervalDays must be positive" }
        require(anchorDate == null || intervalDays != null) { "anchorDate requires intervalDays" }
        require(workdayDates.none { it in holidayDates }) { "A date cannot be both a workday and a holiday" }
    }

    internal fun matchesDayType(date: LocalDate): Boolean = when (dayType) {
        AgentScheduleDayType.ANY -> true
        AgentScheduleDayType.WORKDAY -> isWorkday(date)
        AgentScheduleDayType.HOLIDAY -> !isWorkday(date)
    }

    private fun isWorkday(date: LocalDate): Boolean = when (date) {
        in workdayDates -> true
        in holidayDates -> false
        else -> date.dayOfWeek.value <= DayOfWeek.FRIDAY.value
    }

    fun toJson(): String = Json.encodeToString(
        StoredCalendar(
            intervalDays, anchorDate?.toString(), explicitDates.toIsoDates(), excludedDates.toIsoDates(),
            dayType, workdayDates.toIsoDates(), holidayDates.toIsoDates(),
        ),
    )

    companion object {
        fun fromJson(value: String): AgentScheduleCalendar {
            val stored = Json.decodeFromString<StoredCalendar>(value)
            return AgentScheduleCalendar(
                intervalDays = stored.intervalDays,
                anchorDate = stored.anchorDate?.let(LocalDate::parse),
                explicitDates = stored.explicitDates.toLocalDates(),
                excludedDates = stored.excludedDates.toLocalDates(),
                dayType = stored.dayType,
                workdayDates = stored.workdayDates.toLocalDates(),
                holidayDates = stored.holidayDates.toLocalDates(),
            )
        }

        private fun Set<LocalDate>.toIsoDates(): List<String> = sorted().map(LocalDate::toString)
        private fun List<String>.toLocalDates(): Set<LocalDate> = mapTo(linkedSetOf()) { LocalDate.parse(it) }
    }

    @Serializable
    private data class StoredCalendar(
        val intervalDays: Int? = null,
        val anchorDate: String? = null,
        val explicitDates: List<String> = emptyList(),
        val excludedDates: List<String> = emptyList(),
        val dayType: AgentScheduleDayType = AgentScheduleDayType.ANY,
        val workdayDates: List<String> = emptyList(),
        val holidayDates: List<String> = emptyList(),
    )
}

data class AgentScheduleRule(
    val kind: AgentScheduleKind,
    val startAt: Long,
    val endAt: Long? = null,
    val intervalMinutes: Long? = null,
    val localHour: Int? = null,
    val localMinute: Int? = null,
    /** Monday is bit 0; Sunday is bit 6. */
    val weekdaysMask: Int? = null,
    val timeZoneId: String = "UTC",
    val monthDay: Int? = null,
    val calendar: AgentScheduleCalendar = AgentScheduleCalendar(),
) {
    init {
        require(endAt == null || endAt >= startAt) { "endAt must not precede startAt" }
        require(kind == AgentScheduleKind.DAILY || calendar == AgentScheduleCalendar()) {
            "Calendar policies use a daily wall-clock rule"
        }
        when (kind) {
            AgentScheduleKind.ONCE -> Unit
            AgentScheduleKind.INTERVAL -> require((intervalMinutes ?: 0L) > 0L) {
                "intervalMinutes must be positive"
            }
            AgentScheduleKind.DAILY,
            AgentScheduleKind.WEEKLY,
            AgentScheduleKind.MONTHLY,
            -> {
                require(localHour != null && localHour in 0..23) { "localHour must be in 0..23" }
                require(localMinute != null && localMinute in 0..59) { "localMinute must be in 0..59" }
            }
        }
        if (kind == AgentScheduleKind.WEEKLY) {
            require((weekdaysMask ?: 0) in 1..WEEKDAY_ALL) { "weekdaysMask must contain at least one weekday" }
        }
        require(runCatching { ZoneId.of(timeZoneId) }.isSuccess) { "Unknown time zone: $timeZoneId" }
        if (kind == AgentScheduleKind.MONTHLY) require(monthDay != null && monthDay in 1..31)
    }

    companion object {
        const val WEEKDAY_ALL = 0b1111111
    }
}

sealed interface MissedRunDecision {
    data class Scheduled(val scheduledFor: Long) : MissedRunDecision
    data class RunNow(val scheduledFor: Long, val nextScheduledFor: Long?) : MissedRunDecision
    data class AskUser(val scheduledFor: Long) : MissedRunDecision
    data object Exhausted : MissedRunDecision
}

/** Pure calculation; persistence advances the cursor only after the decision is committed. */
object TaskScheduleCalculator {
    /** A short WorkManager dispatch delay is normal, not a missed user appointment. */
    const val ON_TIME_GRACE_MILLIS = 60_000L

    fun nextOccurrence(rule: AgentScheduleRule, afterExclusive: Long): Long? = when (rule.kind) {
        AgentScheduleKind.ONCE -> rule.startAt.takeIf { it > afterExclusive && rule.isWithinEnd(it) }
        AgentScheduleKind.INTERVAL -> nextInterval(rule, afterExclusive)
        AgentScheduleKind.DAILY -> nextDaily(rule, afterExclusive)
        AgentScheduleKind.WEEKLY -> nextWeekly(rule, afterExclusive)
        AgentScheduleKind.MONTHLY -> nextMonthly(rule, afterExclusive)
    }

    fun decideAfter(
        rule: AgentScheduleRule,
        lastScheduledFor: Long?,
        now: Long,
        missedRunPolicy: MissedRunPolicy,
        nextRunAt: Long? = null,
    ): MissedRunDecision {
        val startCursor = cursorBefore(rule.startAt)
        val cursor = maxOf(lastScheduledFor ?: startCursor, startCursor, nextRunAt?.let(::cursorBefore) ?: startCursor)
        val next = nextOccurrence(rule, cursor) ?: return MissedRunDecision.Exhausted
        if (next > now) return MissedRunDecision.Scheduled(next)
        val onTimeSince = (now.coerceAtLeast(Long.MIN_VALUE + ON_TIME_GRACE_MILLIS)) - ON_TIME_GRACE_MILLIS
        val timely = if (next >= onTimeSince) next else nextOccurrence(rule, cursorBefore(onTimeSince))
        if (timely != null && timely <= now) {
            // Prefer an on-time occurrence over a backlog rather than losing the current slot to catch-up.
            return MissedRunDecision.RunNow(timely, nextOccurrence(rule, now))
        }
        return when (missedRunPolicy) {
            MissedRunPolicy.RUN_ONCE -> MissedRunDecision.RunNow(
                scheduledFor = next,
                nextScheduledFor = nextOccurrence(rule, now),
            )
            MissedRunPolicy.ASK_USER -> MissedRunDecision.AskUser(next)
            MissedRunPolicy.SKIP -> nextOccurrence(rule, now)
                ?.let(MissedRunDecision::Scheduled)
                ?: MissedRunDecision.Exhausted
        }
    }

    private fun nextMonthly(rule: AgentScheduleRule, afterExclusive: Long): Long? {
        val zone = ZoneId.of(rule.timeZoneId)
        val month = java.time.YearMonth.from(Instant.ofEpochMilli(maxOf(afterExclusive, cursorBefore(rule.startAt))).atZone(zone))
        for (offset in 0..2) {
            val current = month.plusMonths(offset.toLong())
            val date = current.atDay(minOf(rule.monthDay!!, current.lengthOfMonth()))
            val millis = resolveLocal(date, LocalTime.of(rule.localHour!!, rule.localMinute!!), zone).toInstant().toEpochMilli()
            if (millis > afterExclusive && millis >= rule.startAt && rule.isWithinEnd(millis)) return millis
        }
        return null
    }

    private fun nextInterval(rule: AgentScheduleRule, afterExclusive: Long): Long? {
        val intervalMillis = Math.multiplyExact(rule.intervalMinutes!!, 60_000L)
        if (afterExclusive < rule.startAt) return rule.startAt.takeIf { rule.isWithinEnd(it) }
        val elapsed = afterExclusive - rule.startAt
        val nextStep = elapsed / intervalMillis + 1L
        val next = runCatching { Math.addExact(rule.startAt, Math.multiplyExact(nextStep, intervalMillis)) }
            .getOrNull() ?: return null
        return next.takeIf { rule.isWithinEnd(it) }
    }

    private fun nextDaily(rule: AgentScheduleRule, afterExclusive: Long): Long? {
        val zone = ZoneId.of(rule.timeZoneId)
        val time = LocalTime.of(rule.localHour!!, rule.localMinute!!)
        val earliestDate = Instant.ofEpochMilli(maxOf(afterExclusive, rule.startAt)).atZone(zone).toLocalDate()
        val latestDate = Instant.ofEpochMilli(rule.endAt ?: Long.MAX_VALUE).atZone(zone).toLocalDate()
        val calendar = rule.calendar
        val interval = calendar.intervalDays?.toLong() ?: 1L
        val anchor = calendar.anchorDate ?: Instant.ofEpochMilli(rule.startAt).atZone(zone).toLocalDate()
        val firstDate = if (calendar.intervalDays != null) maxOf(earliestDate, anchor) else earliestDate
        if (firstDate > latestDate) return null

        fun eligible(date: LocalDate): Long? {
            if (date < firstDate || date > latestDate || date in calendar.excludedDates || !calendar.matchesDayType(date)) return null
            if (calendar.intervalDays != null && (date.toEpochDay() - anchor.toEpochDay()) % interval != 0L) return null
            val candidate = resolveLocal(date, time, zone)
            // A whole civil date can be skipped by a time-zone change; do not run it on an excluded date.
            if (candidate.toLocalDate() != date) return null
            val millis = runCatching { candidate.toInstant().toEpochMilli() }.getOrNull() ?: return null
            return millis.takeIf { it > afterExclusive && it >= rule.startAt && rule.isWithinEnd(it) }
        }

        if (calendar.explicitDates.isNotEmpty()) return calendar.explicitDates.mapNotNull(::eligible).minOrNull()

        val firstDay = firstDate.toEpochDay()
        val phase = Math.floorMod(firstDay - anchor.toEpochDay(), interval)
        var date = LocalDate.ofEpochDay(firstDay + if (phase == 0L) 0L else interval - phase)
        // If the interval always lands on the same weekday and that default cannot match, only
        // finite overrides can match. Jump to those instead of scanning arbitrarily far ahead.
        if (interval % 7L == 0L) {
            val weekday = date.dayOfWeek.value <= DayOfWeek.FRIDAY.value
            val overrides = when {
                calendar.dayType == AgentScheduleDayType.WORKDAY && !weekday -> calendar.workdayDates
                calendar.dayType == AgentScheduleDayType.HOLIDAY && weekday -> calendar.holidayDates
                else -> null
            }
            if (overrides != null) return overrides.mapNotNull(::eligible).minOrNull()
        }
        while (date <= latestDate) {
            eligible(date)?.let { return it }
            date = date.plusDays(interval)
        }
        return null
    }

    private fun nextWeekly(rule: AgentScheduleRule, afterExclusive: Long): Long? {
        val zone = ZoneId.of(rule.timeZoneId)
        val boundaryMillis = maxOf(afterExclusive, cursorBefore(rule.startAt))
        val startDate = Instant.ofEpochMilli(boundaryMillis).atZone(zone).toLocalDate()
        val time = LocalTime.of(rule.localHour!!, rule.localMinute!!)
        for (offset in 0..8) {
            val date = startDate.plusDays(offset.toLong())
            if (!rule.matches(date.dayOfWeek)) continue
            val millis = resolveLocal(date, time, zone).toInstant().toEpochMilli()
            if (millis > afterExclusive && millis >= rule.startAt && rule.isWithinEnd(millis)) return millis
        }
        return null
    }

    private fun resolveLocal(date: LocalDate, time: LocalTime, zone: ZoneId): ZonedDateTime =
        LocalDateTime.of(date, time).atZone(zone).withEarlierOffsetAtOverlap()

    private fun AgentScheduleRule.matches(dayOfWeek: DayOfWeek): Boolean =
        weekdaysMask?.and(1 shl (dayOfWeek.value - 1)) != 0

    private fun AgentScheduleRule.isWithinEnd(candidate: Long): Boolean = endAt == null || candidate <= endAt

    private fun cursorBefore(startAt: Long): Long =
        if (startAt == Long.MIN_VALUE) Long.MIN_VALUE else startAt - 1L
}
