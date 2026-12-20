package io.github.mangi.nexo.fork.tasks

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Resume only the destinations requested when the scheduled card was written. */
internal class ProactiveDigestDispatch(
    private val repository: ProactiveProposalStore,
    private val delivery: ProactiveDigestDelivery?,
) {
    private val governance = repository.governanceEngine()

    fun canDeliver(now: Long): Boolean = delivery != null && governance.settings().enabled &&
        !governance.isQuietHours(now) && !governance.isDndActive() &&
        !governance.isDemoted(ProactiveProposalCategory.DIGEST)

    suspend fun recover(period: ProactiveDigestPeriod, day: String, now: Long): Boolean {
        if (!canDeliver(now)) return false
        val row = repository.latestDigest("digest:${period.name.lowercase()}:$day") ?: return false
        if (row.status != ProactiveProposalStatus.PENDING.name || row.expiresAt?.let { it <= now } == true) return false
        val payload = parseProposalPayload(row.category, row.actionPayloadJson) ?: return false
        if (payload.optString("period") != period.name || payload.optString("date") != day) return false
        val body = payload.optString("body").takeIf { it.isNotBlank() } ?: return false
        deliver(row, period, body, now, manual = false)
        return true
    }

    suspend fun deliver(
        row: ProactiveProposalEntity,
        period: ProactiveDigestPeriod,
        body: String,
        now: Long,
        manual: Boolean,
    ) {
        val target = delivery ?: return
        if (!canDeliver(now) || row.parsedDeliveryMode() == ProactiveDeliveryMode.DIGEST_BATCH) return
        val payload = parseProposalPayload(row.category, row.actionPayloadJson) ?: return
        val channel = governance.settings().digestDeliveryChannel
        val chatAt = if (manual) now else payload.optLong("chatRequestedAt", -1L)
        val notifyAt = if (manual) now else payload.optLong("notificationRequestedAt", -1L)
        val writesChat = target.supportsDedicatedChat && channel.writesToDigestChat && chatAt in 0L..now
        currentCoroutineContext().ensureActive()
        val chatWritten = !writesChat || tryProactiveSource {
            target.deliverToDedicatedChat(period, row.title, body, chatAt)
        }.getOrDefault(false)
        currentCoroutineContext().ensureActive()
        if (channel.sendsNotification && notifyAt in 0L..now && canDeliver(now) &&
            row.parsedDeliveryMode() == ProactiveDeliveryMode.HEADS_UP && !governance.wasNotified(row.id)
        ) {
            val posted = tryProactiveSource {
                target.postDigestNotification(period, period.notificationTitle, row.shortSummary, body, writesChat)
            }.getOrDefault(false)
            if (posted) governance.setNotified(row.id, true)
        }
        if (!manual && !chatWritten) throw java.io.IOException("Digest chat write not confirmed")
    }
}
