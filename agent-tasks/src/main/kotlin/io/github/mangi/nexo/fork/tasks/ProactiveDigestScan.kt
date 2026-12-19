package io.github.mangi.nexo.fork.tasks

import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object ProactiveDigestScan {
    private const val DIGEST_WINDOW_MINUTES = 180
    private val digestLock = Mutex()

    /** Periodic and alarm-triggered workers can overlap. Read the last delivered day inside the lock. */
    suspend fun run(
        watcher: ProactiveContextWatcher,
        emitters: ProactiveEngagementEmitters,
        governance: AttentionGovernanceEngine,
        settings: ProactiveGovernanceSettings,
        prefs: AttentionGovernancePrefs,
        now: Long,
        manual: Boolean,
        scanRoutines: suspend (Long) -> Int,
    ): Int {
        currentCoroutineContext().ensureActive()
        var emittedCount = if (settings.upcomingContextEnabled) {
            watcher.scanUpcoming(now).size
        } else {
            0
        }

        if (settings.commitmentFollowUpEnabled) {
            emittedCount += emitters.scanCommitmentFollowUps(now).size
        }
        if (settings.statusAlertEnabled) {
            emittedCount += emitters.scanStatusAlerts(now).size
        }

        val zone = ZoneId.systemDefault()
        val localDateTime = Instant.ofEpochMilli(now).atZone(zone)
        val dayIso = localDateTime.toLocalDate().toString()
        val minuteOfDay = localDateTime.hour * 60 + localDateTime.minute

        val digestCreated = digestLock.withLock {
            currentCoroutineContext().ensureActive()
            val duePeriod = resolveDueDigestPeriod(
                settings = settings,
                minuteOfDay = minuteOfDay,
                dayIso = dayIso,
                lastMorningDay = prefs.lastDigestDay(ProactiveDigestPeriod.MORNING.name),
                lastEveningDay = prefs.lastDigestDay(ProactiveDigestPeriod.EVENING.name),
                manual = manual,
            )
            if (duePeriod == null) return@withLock false
            val recovered = !manual && watcher.recoverDigestChat(duePeriod, now)
            val created = !recovered && watcher.compileAndSubmitDigest(duePeriod, now, bypassCooldown = manual) != null
            currentCoroutineContext().ensureActive()
            if (!manual && (created || recovered)) prefs.markDigestDay(duePeriod.name, dayIso)
            created
        }
        if (digestCreated) emittedCount++

        if (!governance.isQuietHours(now)) {
            if (settings.routineInferenceEnabled) {
                emittedCount += scanRoutines(now)
            }
            if (settings.proactiveCheckInEnabled) {
                if (emitters.emitCheckInIfEligible(now) != null) emittedCount++
            }
        }
        return emittedCount
    }

    fun resolveDueDigestPeriod(
        settings: ProactiveGovernanceSettings,
        minuteOfDay: Int,
        dayIso: String,
        lastMorningDay: String?,
        lastEveningDay: String?,
        manual: Boolean = false,
    ): ProactiveDigestPeriod? {
        if (manual) {
            return if (minuteOfDay < 15 * 60) ProactiveDigestPeriod.MORNING else ProactiveDigestPeriod.EVENING
        }
        if (settings.morningDigestEnabled &&
            lastMorningDay != dayIso &&
            isWithinDigestWindow(minuteOfDay, settings.morningDigestMinute)
        ) {
            return ProactiveDigestPeriod.MORNING
        }
        if (settings.eveningDigestEnabled &&
            lastEveningDay != dayIso &&
            isWithinDigestWindow(minuteOfDay, settings.eveningDigestMinute)
        ) {
            return ProactiveDigestPeriod.EVENING
        }
        return null
    }

    fun isWithinDigestWindow(minuteOfDay: Int, targetMinute: Int): Boolean {
        val diff = (minuteOfDay - targetMinute + 1440) % 1440
        return diff in 0..DIGEST_WINDOW_MINUTES
    }

    fun nextDigestTriggerEpochMs(
        settings: ProactiveGovernanceSettings,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        if (!settings.enabled) return null
        val targetMinutes = buildList {
            if (settings.morningDigestEnabled) add(settings.morningDigestMinute)
            if (settings.eveningDigestEnabled) add(settings.eveningDigestMinute)
        }
        if (targetMinutes.isEmpty()) return null
        val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zone)
        val today = nowZdt.toLocalDate()
        return targetMinutes.map { minute ->
            val h = (minute / 60).coerceIn(0, 23)
            val m = (minute % 60).coerceIn(0, 59)
            var candidate = today.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
            if (candidate <= nowMs + 30_000L) {
                candidate = today.plusDays(1).atTime(h, m).atZone(zone).toInstant().toEpochMilli()
            }
            candidate
        }.minOrNull()
    }
}
