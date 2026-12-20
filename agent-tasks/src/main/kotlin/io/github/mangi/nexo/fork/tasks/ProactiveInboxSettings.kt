package io.github.mangi.nexo.fork.tasks

/** Apply the user's choice before rescheduling so the alarm reads the new settings. */
class ProactiveInboxSettings(
    private val governance: AttentionGovernanceEngine,
    private val sync: () -> Unit,
) {
    fun setEnabled(enabled: Boolean) {
        governance.setEnabled(enabled)
        sync()
    }

    fun setDigestEnabled(period: ProactiveDigestPeriod, enabled: Boolean) {
        when (period) {
            ProactiveDigestPeriod.MORNING -> governance.setMorningDigestEnabled(enabled)
            ProactiveDigestPeriod.EVENING -> governance.setEveningDigestEnabled(enabled)
        }
        sync()
    }

    fun setDigestTime(period: ProactiveDigestPeriod, minuteOfDay: Int) {
        when (period) {
            ProactiveDigestPeriod.MORNING -> governance.setMorningDigestTime(minuteOfDay)
            ProactiveDigestPeriod.EVENING -> governance.setEveningDigestTime(minuteOfDay)
        }
        sync()
    }

    fun cycleDailyCap(current: Int): Int {
        val options = ProactiveGovernanceSettings.DAILY_PROACTIVE_CAP_OPTIONS
        val next = options[(options.indexOf(current) + 1) % options.size]
        governance.setDailyProactiveCap(next)
        return next
    }

    fun cycleQuietHours(settings: ProactiveGovernanceSettings) {
        val (enabled, start, end) = nextQuietHoursPreset(settings)
        governance.setQuietHours(enabled, start, end)
    }
}

private fun nextQuietHoursPreset(settings: ProactiveGovernanceSettings): Triple<Boolean, Int, Int> = when {
    !settings.quietHoursEnabled -> Triple(true, 23 * 60, 7 * 60 + 30)
    settings.quietStartMinute == 23 * 60 && settings.quietEndMinute == 7 * 60 + 30 -> Triple(true, 22 * 60, 8 * 60)
    else -> Triple(false, 23 * 60, 7 * 60 + 30)
}

fun groupInboxProposals(
    proposals: List<ProactiveProposalEntity>,
): Pair<List<ProactiveProposalEntity>, List<ProactiveProposalEntity>> =
    proposals.partition { it.deliveryMode != ProactiveDeliveryMode.DIGEST_BATCH.name }
