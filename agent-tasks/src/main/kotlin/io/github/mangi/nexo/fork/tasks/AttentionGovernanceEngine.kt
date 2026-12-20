package io.github.mangi.nexo.fork.tasks

import android.app.NotificationManager
import android.content.Context
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.flow.StateFlow

data class AttentionGovernanceDecision(
    val deliveryMode: ProactiveDeliveryMode,
    val reason: String,
)

/**
 * Deterministic Attention Governance Engine governing proactive proposal delivery.
 * Enforces:
 * - master enabled toggle
 * - per-dedupKey cooldown
 * - 3-strike consecutive dismissal learning -> automatic silent DIGEST_BATCH demotion
 * - configurable Quiet Hours (default 23:00-07:30)
 * - Android Do Not Disturb (`NotificationManager.currentInterruptionFilter`)
 * - hourly (default 2) & daily (default 8) heads-up budgets
 */
class AttentionGovernanceEngine(
    context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zoneId: () -> ZoneId = ZoneId::systemDefault,
    private val dndActiveProvider: (() -> Boolean)? = null,
) {
    private val appContext = context.applicationContext ?: context
    private val prefs = AttentionGovernancePrefs(appContext)

    internal fun wasNotified(id: String) = prefs.wasNotified(id)
    internal fun setNotified(id: String, posted: Boolean) = prefs.setNotified(id, posted)

    fun settings(): ProactiveGovernanceSettings = prefs.readSettings()

    fun observeSettings(): StateFlow<ProactiveGovernanceSettings> =
        AttentionGovernancePrefs.observeSettings(appContext)

    fun updateSettings(
        transform: (ProactiveGovernanceSettings) -> ProactiveGovernanceSettings,
    ): ProactiveGovernanceSettings = prefs.writeSettings(transform(prefs.readSettings()))

    fun setEnabled(enabled: Boolean): ProactiveGovernanceSettings =
        updateSettings { it.copy(enabled = enabled) }

    fun setQuietHours(enabled: Boolean, startMinute: Int, endMinute: Int): ProactiveGovernanceSettings =
        updateSettings {
            it.copy(
                quietHoursEnabled = enabled,
                quietStartMinute = startMinute,
                quietEndMinute = endMinute,
            )
        }

    fun setMorningDigestEnabled(enabled: Boolean): ProactiveGovernanceSettings =
        updateSettings { it.copy(morningDigestEnabled = enabled) }

    fun setMorningDigestTime(minuteOfDay: Int): ProactiveGovernanceSettings =
        updateSettings { it.copy(morningDigestMinute = minuteOfDay.coerceIn(0, 1439)) }

    fun setEveningDigestEnabled(enabled: Boolean): ProactiveGovernanceSettings =
        updateSettings { it.copy(eveningDigestEnabled = enabled) }

    fun setEveningDigestTime(minuteOfDay: Int): ProactiveGovernanceSettings =
        updateSettings { it.copy(eveningDigestMinute = minuteOfDay.coerceIn(0, 1439)) }

    fun setDigestDeliveryChannel(channel: DigestDeliveryChannel): ProactiveGovernanceSettings =
        prefs.setDigestDeliveryChannel(channel)

    fun setCustomDigestTopics(topics: List<String>): ProactiveGovernanceSettings =
        prefs.setCustomDigestTopics(topics)

    fun addCustomDigestTopic(topic: String): ProactiveGovernanceSettings =
        prefs.addCustomDigestTopic(topic)

    fun removeCustomDigestTopic(topic: String): ProactiveGovernanceSettings =
        prefs.removeCustomDigestTopic(topic)

    fun setScreenshotObserverEnabled(@Suppress("UNUSED_PARAMETER") enabled: Boolean): ProactiveGovernanceSettings =
        updateSettings { it.copy(screenshotObserverEnabled = false) }

    fun setUpcomingContextEnabled(enabled: Boolean): ProactiveGovernanceSettings =
        updateSettings { it.copy(upcomingContextEnabled = enabled) }

    fun setNotificationClassifierEnabled(enabled: Boolean): ProactiveGovernanceSettings =
        updateSettings { it.copy(notificationClassifierEnabled = enabled) }

    fun setCommitmentFollowUpEnabled(enabled: Boolean): ProactiveGovernanceSettings =
        updateSettings { it.copy(commitmentFollowUpEnabled = enabled) }

    fun setStatusAlertEnabled(enabled: Boolean): ProactiveGovernanceSettings =
        updateSettings { it.copy(statusAlertEnabled = enabled) }

    fun setRoutineInferenceEnabled(enabled: Boolean): ProactiveGovernanceSettings =
        updateSettings { it.copy(routineInferenceEnabled = enabled) }

    fun setProactiveCheckInEnabled(enabled: Boolean): ProactiveGovernanceSettings =
        updateSettings { it.copy(proactiveCheckInEnabled = enabled) }

    fun setDailyProactiveCap(cap: Int): ProactiveGovernanceSettings =
        updateSettings { it.copy(dailyProactiveCap = cap.coerceIn(1, 20)) }

    fun setBudgets(maxPerHour: Int, maxPerDay: Int): ProactiveGovernanceSettings =
        updateSettings {
            it.copy(
                maxHeadsUpPerHour = maxPerHour.coerceIn(0, 20),
                maxHeadsUpPerDay = maxPerDay.coerceIn(0, 60),
            )
        }

    fun isQuietHours(nowMs: Long = clock()): Boolean {
        val current = prefs.readSettings()
        if (!current.quietHoursEnabled) return false
        val local = Instant.ofEpochMilli(nowMs).atZone(zoneId()).toLocalTime()
        val minuteOfDay = local.hour * 60 + local.minute
        val start = current.quietStartMinute
        val end = current.quietEndMinute
        if (start == end) return false
        return if (start < end) {
            minuteOfDay in start until end
        } else {
            minuteOfDay >= start || minuteOfDay < end
        }
    }

    fun isDndActive(): Boolean {
        dndActiveProvider?.let { return it() }
        return runCatching {
            val nm = appContext.getSystemService(NotificationManager::class.java) ?: return false
            val filter = nm.currentInterruptionFilter
            filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
                filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        }.getOrDefault(false)
    }

    fun isDemoted(
        category: ProactiveProposalCategory,
        sourcePackage: String? = null,
    ): Boolean {
        val demoted = prefs.demotedKeys()
        if (demoted.isEmpty()) return false
        val pkgKey = dismissalKey(category, sourcePackage)
        val catKey = dismissalKey(category, null)
        return pkgKey in demoted || catKey in demoted
    }

    fun consecutiveDismissals(
        category: ProactiveProposalCategory,
        sourcePackage: String? = null,
    ): Int {
        val pkgCount = if (!sourcePackage.isNullOrBlank()) {
            prefs.dismissalStreak(dismissalKey(category, sourcePackage))
        } else {
            0
        }
        val catCount = prefs.dismissalStreak(dismissalKey(category, null))
        return maxOf(pkgCount, catCount)
    }

    fun evaluate(
        category: ProactiveProposalCategory,
        urgency: ProactiveProposalUrgency,
        dedupKey: String,
        sourcePackage: String? = null,
        cooldownMs: Long = DEFAULT_COOLDOWN_MS,
        nowMs: Long = clock(),
    ): AttentionGovernanceDecision {
        val current = prefs.readSettings()
        if (!current.enabled) {
            return AttentionGovernanceDecision(ProactiveDeliveryMode.SUPPRESSED, "proactive_disabled")
        }
        when (category) {
            ProactiveProposalCategory.ROUTINE -> if (!current.routineInferenceEnabled) {
                return AttentionGovernanceDecision(ProactiveDeliveryMode.SUPPRESSED, "routine_disabled")
            }
            ProactiveProposalCategory.COMMITMENT -> if (!current.commitmentFollowUpEnabled) {
                return AttentionGovernanceDecision(ProactiveDeliveryMode.SUPPRESSED, "commitment_disabled")
            }
            ProactiveProposalCategory.STATUS_ALERT -> if (!current.statusAlertEnabled) {
                return AttentionGovernanceDecision(ProactiveDeliveryMode.SUPPRESSED, "status_alert_disabled")
            }
            ProactiveProposalCategory.CHECK_IN -> {
                if (!current.proactiveCheckInEnabled) {
                    return AttentionGovernanceDecision(ProactiveDeliveryMode.SUPPRESSED, "check_in_disabled")
                }
                if (isQuietHours(nowMs)) {
                    return AttentionGovernanceDecision(ProactiveDeliveryMode.SUPPRESSED, "check_in_quiet_hours")
                }
            }
            else -> Unit
        }

        val cleanDedup = dedupKey.trim()
        if (cleanDedup.isNotEmpty() && cooldownMs > 0L) {
            val lastAt = prefs.lastEmittedAt(cleanDedup)
            if (lastAt != null && nowMs - lastAt in 0L until cooldownMs) {
                return AttentionGovernanceDecision(ProactiveDeliveryMode.SUPPRESSED, "dedup_cooldown")
            }
        }

        if (isDemoted(category, sourcePackage)) {
            return AttentionGovernanceDecision(ProactiveDeliveryMode.DIGEST_BATCH, "demoted_by_dismissals")
        }

        if (category == ProactiveProposalCategory.DIGEST) {
            if (isQuietHours(nowMs)) {
                return AttentionGovernanceDecision(ProactiveDeliveryMode.CARD_ONLY, "quiet_hours")
            }
            return if (current.digestDeliveryChannel.sendsNotification) {
                if (isDndActive()) {
                    AttentionGovernanceDecision(ProactiveDeliveryMode.CARD_ONLY, "digest_android_dnd")
                } else {
                    AttentionGovernanceDecision(ProactiveDeliveryMode.HEADS_UP, "digest_notification")
                }
            } else {
                AttentionGovernanceDecision(ProactiveDeliveryMode.CARD_ONLY, "digest_card")
            }
        }

        if (isQuietHours(nowMs)) {
            return AttentionGovernanceDecision(ProactiveDeliveryMode.DIGEST_BATCH, "quiet_hours")
        }

        if (isDndActive()) {
            return AttentionGovernanceDecision(ProactiveDeliveryMode.CARD_ONLY, "android_dnd")
        }

        return when (urgency) {
            ProactiveProposalUrgency.LOW ->
                AttentionGovernanceDecision(ProactiveDeliveryMode.DIGEST_BATCH, "low_urgency")

            ProactiveProposalUrgency.NORMAL ->
                AttentionGovernanceDecision(ProactiveDeliveryMode.CARD_ONLY, "normal_urgency")

            ProactiveProposalUrgency.HIGH -> {
                val recent24h = prefs.readHeadsUpTimestamps(nowMs - DAY_MS)
                val lastHourCount = recent24h.count { nowMs - it in 0L until HOUR_MS }
                val lastDayCount = recent24h.count { nowMs - it in 0L until DAY_MS }
                when {
                    lastHourCount >= current.maxHeadsUpPerHour ->
                        AttentionGovernanceDecision(ProactiveDeliveryMode.CARD_ONLY, "hourly_cap_reached")

                    lastDayCount >= current.maxHeadsUpPerDay ->
                        AttentionGovernanceDecision(ProactiveDeliveryMode.CARD_ONLY, "daily_cap_reached")

                    else ->
                        AttentionGovernanceDecision(ProactiveDeliveryMode.HEADS_UP, "within_budget")
                }
            }
        }
    }

    fun recordEmitted(
        dedupKey: String,
        deliveryMode: ProactiveDeliveryMode,
        nowMs: Long = clock(),
        countTowardHeadsUpBudget: Boolean = true,
    ) {
        val cleanDedup = dedupKey.trim()
        if (cleanDedup.isNotEmpty()) {
            prefs.recordDedupEmitted(cleanDedup, nowMs)
        }
        if (deliveryMode == ProactiveDeliveryMode.HEADS_UP && countTowardHeadsUpBudget) {
            prefs.recordHeadsUpTimestamp(nowMs, minRetainMs = nowMs - DAY_MS)
        }
    }

    /**
     * Records a user dismissal for `(category, sourcePackage?)`.
     * Returns `true` if the consecutive dismissal threshold ([DEMOTION_STRIKE_LIMIT]) was reached
     * and the category/source was automatically demoted to silent [ProactiveDeliveryMode.DIGEST_BATCH].
     */
    fun recordDismissed(
        category: ProactiveProposalCategory,
        sourcePackage: String? = null,
    ): Boolean {
        val key = dismissalKey(category, sourcePackage)
        val nextStreak = prefs.dismissalStreak(key) + 1
        prefs.setDismissalStreak(key, nextStreak)
        var demoted = false
        if (nextStreak >= DEMOTION_STRIKE_LIMIT) {
            prefs.setDemoted(key, true)
            demoted = true
        }
        if (!sourcePackage.isNullOrBlank()) {
            val catKey = dismissalKey(category, null)
            val catStreak = prefs.dismissalStreak(catKey) + 1
            prefs.setDismissalStreak(catKey, catStreak)
            if (catStreak >= DEMOTION_STRIKE_LIMIT) {
                prefs.setDemoted(catKey, true)
                demoted = true
            }
        }
        return demoted
    }

    /** User acceptance resets consecutive dismissal streaks and lifts automatic demotion. */
    fun recordAccepted(
        category: ProactiveProposalCategory,
        sourcePackage: String? = null,
    ) {
        resetDemotion(category, sourcePackage)
    }

    fun resetDemotion(
        category: ProactiveProposalCategory,
        sourcePackage: String? = null,
    ) {
        if (sourcePackage.isNullOrBlank()) {
            prefs.clearDemotionsForPrefix("${category.name}|")
            return
        }
        val catKey = dismissalKey(category, null)
        prefs.setDismissalStreak(catKey, 0)
        prefs.setDemoted(catKey, false)
        val pkgKey = dismissalKey(category, sourcePackage)
        prefs.setDismissalStreak(pkgKey, 0)
        prefs.setDemoted(pkgKey, false)
    }

    fun resetAllDemotions() {
        prefs.clearAllDemotions()
    }

    fun demotedCategories(): Set<String> = prefs.demotedKeys()

    fun demotedCategoryList(keys: Set<String> = prefs.demotedKeys()): List<ProactiveProposalCategory> =
        keys
            .mapNotNull { key ->
                val raw = key.substringBefore('|')
                ProactiveProposalCategory.entries.firstOrNull { it.name == raw }
            }
            .distinct()

    fun observeDemotedKeys(): StateFlow<Set<String>> =
        AttentionGovernancePrefs.observeDemotedKeys(appContext)

    fun lastRunHealth(): ProactiveLastRunHealth? = prefs.readLastRunHealth()

    fun observeLastRunHealth(): StateFlow<ProactiveLastRunHealth?> =
        AttentionGovernancePrefs.observeLastRunHealth(appContext)

    fun clearForTests() {
        prefs.clearForTests()
    }

    companion object {
        const val DEMOTION_STRIKE_LIMIT = 3
        const val HOUR_MS = 60L * 60L * 1_000L
        const val DAY_MS = 24L * HOUR_MS
        const val DEFAULT_COOLDOWN_MS = 30L * 60L * 1_000L

        fun dismissalKey(
            category: ProactiveProposalCategory,
            sourcePackage: String?,
        ): String {
            val pkg = sourcePackage?.trim()?.lowercase().orEmpty()
            return if (pkg.isEmpty()) "${category.name}|*" else "${category.name}|$pkg"
        }
    }
}
