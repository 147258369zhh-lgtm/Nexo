package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.core.AndroidAgentLogger
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/** Optional sources can fail independently. A cancelled scan must stop before reading the next source. */
inline fun <T> tryProactiveSource(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    AndroidAgentLogger.warn("Proactive source unavailable: " + failure.javaClass.simpleName)
    Result.failure(failure)
}

/**
 * T-minus watcher for upcoming meetings (T-30m), flights/trains (T-2h), bills,
 * and Morning/Evening Digest compilation (read-only context -> concise proposal cards).
 */
class ProactiveContextWatcher(
    private val repository: ProactiveProposalStore,
    private val dataSource: ProactiveContextDataSource,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zoneId: () -> ZoneId = ZoneId::systemDefault,
    private val topicBriefingProvider: DigestTopicBriefingProvider? = null,
    private val digestDelivery: ProactiveDigestDelivery? = null,
) {
    suspend fun scanUpcoming(nowMs: Long = clock()): List<ProactiveProposalEntity> {
        val settings = repository.governanceEngine().settings()
        if (!settings.enabled || !settings.upcomingContextEnabled) return emptyList()
        val emitted = mutableListOf<ProactiveProposalEntity>()

        // 1. T-30m upcoming meeting -> pre-meeting brief proposal
        currentCoroutineContext().ensureActive()
        val meetings = tryProactiveSource { dataSource.upcomingMeetings(nowMs, MEETING_LOOKAHEAD_MS) }.getOrDefault(emptyList())
        for (meeting in meetings) {
            val delta = meeting.startAtMs - nowMs
            if (delta !in 1L..MEETING_LOOKAHEAD_MS) continue
            val mins = ((delta + 59_999L) / 60_000L).coerceAtLeast(1L)
            val payload = JSONObject()
                .put("eventId", meeting.id)
                .put("title", meeting.title)
                .put("startAtMs", meeting.startAtMs)
                .put("location", meeting.location)
                .toString()
            val draft = ProactiveProposalDraft(
                dedupKey = "tminus:meeting:${meeting.id}",
                category = ProactiveProposalCategory.MEETING,
                urgency = ProactiveProposalUrgency.HIGH,
                title = "会前准备 · ${meeting.title.take(12)}",
                shortSummary = "${mins}分钟后开始",
                actionType = ProactiveActions.ACTION_PREPARE_MEETING_BRIEF,
                actionPayloadJson = payload,
                ttlMs = delta + 30L * 60L * 1_000L,
                cooldownMs = 4L * 60L * 60L * 1_000L,
            )
            currentCoroutineContext().ensureActive()
            repository.submit(draft).proposal?.let(emitted::add)
        }

        // 2. T-2h flight/train -> travel checklist proposal
        currentCoroutineContext().ensureActive()
        val travels = tryProactiveSource { dataSource.upcomingTravels(nowMs, TRAVEL_LOOKAHEAD_MS) }.getOrDefault(emptyList())
        for (trip in travels) {
            val delta = trip.departAtMs - nowMs
            if (delta !in 1L..TRAVEL_LOOKAHEAD_MS) continue
            val mins = ((delta + 59_999L) / 60_000L).coerceAtLeast(1L)
            val label = trip.number.ifBlank { trip.title }.take(10)
            val summary = if (mins >= 60L) "约${mins / 60}小时后出发" else "${mins}分钟后出发"
            val payload = JSONObject()
                .put("tripId", trip.id)
                .put("number", trip.number)
                .put("title", trip.title)
                .put("departAtMs", trip.departAtMs)
                .put("origin", trip.origin)
                .put("destination", trip.destination)
                .toString()
            val draft = ProactiveProposalDraft(
                dedupKey = "tminus:travel:${trip.id}",
                category = ProactiveProposalCategory.TRAVEL,
                urgency = ProactiveProposalUrgency.HIGH,
                title = "出行清单 · $label",
                shortSummary = summary.take(12),
                actionType = ProactiveActions.ACTION_OPEN_TRAVEL_BRIEF,
                actionPayloadJson = payload,
                ttlMs = delta + 60L * 60L * 1_000L,
                cooldownMs = 6L * 60L * 60L * 1_000L,
            )
            currentCoroutineContext().ensureActive()
            repository.submit(draft).proposal?.let(emitted::add)
        }

        // 3. Upcoming / recent bill review proposal (read-only review, never auto-pays)
        currentCoroutineContext().ensureActive()
        val bills = tryProactiveSource { dataSource.upcomingBills(nowMs, BILL_LOOKBACK_MS) }.getOrDefault(emptyList())
        for (bill in bills.take(3)) {
            val summary = if (bill.amountText.isNotBlank()) {
                "${bill.label.take(6)} ${bill.amountText}".take(12)
            } else {
                bill.label.take(12)
            }
            val payload = JSONObject()
                .put("billId", bill.id)
                .put("label", bill.label)
                .put("amount", bill.amountText)
                .toString()
            val draft = ProactiveProposalDraft(
                dedupKey = "tminus:bill:${bill.id}",
                category = ProactiveProposalCategory.BILL,
                urgency = ProactiveProposalUrgency.NORMAL,
                title = "账单核对",
                shortSummary = summary,
                actionType = ProactiveActions.ACTION_REVIEW_BILL,
                actionPayloadJson = payload,
                ttlMs = 48L * 60L * 60L * 1_000L,
                cooldownMs = 24L * 60L * 60L * 1_000L,
            )
            currentCoroutineContext().ensureActive()
            repository.submit(draft).proposal?.let(emitted::add)
        }
        return emitted
    }

    suspend fun compileAndSubmitDigest(
        period: ProactiveDigestPeriod,
        nowMs: Long = clock(),
        bypassCooldown: Boolean = false,
    ): ProactiveProposalEntity? {
        val settings = repository.governanceEngine().settings()
        if (!settings.enabled) return null
        val localDate = Instant.ofEpochMilli(nowMs).atZone(zoneId()).toLocalDate()
        currentCoroutineContext().ensureActive()
        val meetings = tryProactiveSource { dataSource.upcomingMeetings(nowMs, DAY_MS) }.getOrDefault(emptyList())
        currentCoroutineContext().ensureActive()
        val travels = tryProactiveSource { dataSource.upcomingTravels(nowMs, DAY_MS) }.getOrDefault(emptyList())
        currentCoroutineContext().ensureActive()
        val bills = tryProactiveSource { dataSource.upcomingBills(nowMs, BILL_LOOKBACK_MS) }.getOrDefault(emptyList())
        currentCoroutineContext().ensureActive()
        val recapLines = if (period == ProactiveDigestPeriod.EVENING) {
            tryProactiveSource { dataSource.todayCompletedRecap(nowMs) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val activeNonDigest = repository.listActive().filter { it.parsedCategory() != ProactiveProposalCategory.DIGEST }
        val pendingCount = activeNonDigest.size
        val silentBatched = activeNonDigest.filter { it.deliveryMode == ProactiveDeliveryMode.DIGEST_BATCH.name }
        currentCoroutineContext().ensureActive()
        val activeTasks = tryProactiveSource { dataSource.activeTaskCount() }.getOrDefault(0)
        val customTopics = settings.customDigestTopics
        currentCoroutineContext().ensureActive()
        val topicBriefings = if (customTopics.isNotEmpty()) {
            tryProactiveSource {
                topicBriefingProvider?.fetchBriefings(customTopics, nowMs)
            }.getOrNull() ?: customTopics.map { DigestTopicBriefing.offlineFallback(it) }
        } else {
            emptyList()
        }

        val parts = buildList {
            if (recapLines.isNotEmpty()) add("${recapLines.size}复盘")
            if (meetings.isNotEmpty()) add("${meetings.size}日程")
            if (travels.isNotEmpty()) add("${travels.size}行程")
            if (bills.isNotEmpty()) add("${bills.size}账单")
            if (topicBriefings.isNotEmpty()) add("${topicBriefings.size}主题")
            if (pendingCount > 0) add("${pendingCount}建议")
            if (activeTasks > 0) add("${activeTasks}任务")
        }
        val shortSummary = if (parts.isEmpty()) "今日安排平稳" else parts.joinToString(" · ").take(24)
        val hmFormatter = DateTimeFormatter.ofPattern("HH:mm")
        val meetingLines = meetings.take(6).map { m ->
            val timeStr = Instant.ofEpochMilli(m.startAtMs).atZone(zoneId()).format(hmFormatter)
            if (m.location.isNotBlank()) "$timeStr ${m.title}（${m.location}）" else "$timeStr ${m.title}"
        }
        val travelLines = travels.take(4).map { t ->
            val timeStr = Instant.ofEpochMilli(t.departAtMs).atZone(zoneId()).format(hmFormatter)
            val route = listOf(t.origin, t.destination).filter(String::isNotBlank).joinToString("→")
            val tag = t.number.ifBlank { t.title }
            if (route.isNotBlank()) "$timeStr $tag（$route）" else "$timeStr $tag"
        }
        val billLines = bills.take(5).map { b ->
            if (b.amountText.isNotBlank()) "${b.label} ${b.amountText}" else b.label
        }
        val digestBody = buildString {
            appendLine("## ${period.notificationTitle} · $localDate")
            if (recapLines.isNotEmpty()) {
                appendLine()
                appendLine("### 今日复盘（${recapLines.size} 项）")
                recapLines.forEach { appendLine("- $it") }
            }
            if (meetingLines.isNotEmpty()) {
                appendLine()
                appendLine("### ${if (period == ProactiveDigestPeriod.EVENING) "明日与后续日程" else "日程安排"}（${meetings.size} 项）")
                meetingLines.forEach { appendLine("- $it") }
            }
            if (travelLines.isNotEmpty()) {
                appendLine()
                appendLine("### 出行安排（${travels.size} 项）")
                travelLines.forEach { appendLine("- $it") }
            }
            if (billLines.isNotEmpty()) {
                appendLine()
                appendLine("### 近期账单（${bills.size} 项）")
                billLines.forEach { appendLine("- $it") }
            }
            if (silentBatched.isNotEmpty()) {
                appendLine()
                appendLine("### 静默汇总建议（${silentBatched.size} 条）")
                silentBatched.take(8).forEach { item ->
                    val detail = if (item.shortSummary.isNotBlank()) " · ${item.shortSummary}" else ""
                    appendLine("- [${item.parsedCategory().label}] ${item.title}$detail")
                }
            }
            if (topicBriefings.isNotEmpty()) {
                appendLine()
                appendLine("### 自定义关注主题（${topicBriefings.size} 项）")
                topicBriefings.forEach { briefing ->
                    appendLine("**${briefing.topic}**")
                    if (briefing.highlights.isNotEmpty()) {
                        briefing.highlights.forEach { item ->
                            val detail = if (item.snippet.isNotBlank()) "：${item.snippet}" else ""
                            appendLine("- ${item.title}$detail")
                        }
                    } else {
                        appendLine("- ${briefing.fallbackNote ?: DigestTopicBriefing.OFFLINE_FALLBACK_NOTE}")
                    }
                }
            }
            if (pendingCount > 0 || activeTasks > 0) {
                appendLine()
                if (pendingCount > 0) appendLine("- 待处理建议：$pendingCount 条")
                if (activeTasks > 0) appendLine("- 已启用自动任务：$activeTasks 项")
            }
            if (recapLines.isEmpty() && meetingLines.isEmpty() && travelLines.isEmpty() && billLines.isEmpty() &&
                silentBatched.isEmpty() && topicBriefings.isEmpty() && pendingCount == 0 && activeTasks == 0
            ) {
                appendLine("今日安排平稳，暂无待办事项。")
            }
        }.trim()
        val topicJson = JSONArray().apply {
            topicBriefings.forEach { briefing ->
                put(
                    JSONObject()
                        .put("topic", briefing.topic)
                        .put("highlights", JSONArray(briefing.highlights.map { it.title }))
                        .put("fallbackNote", briefing.fallbackNote.orEmpty()),
                )
            }
        }
        val channel = settings.digestDeliveryChannel
        val payload = JSONObject()
            .apply {
                if (!bypassCooldown && channel.writesToDigestChat && digestDelivery != null) put("chatRequestedAt", nowMs)
            }
            .put("period", period.name)
            .put("date", localDate.toString())
            .put("recapLines", JSONArray(recapLines))
            .put("silentBatchCount", silentBatched.size)
            .put("meetingCount", meetings.size)
            .put("nextMeeting", meetings.firstOrNull()?.title.orEmpty())
            .put("meetings", JSONArray(meetingLines))
            .put("travelCount", travels.size)
            .put("nextTravel", travels.firstOrNull()?.number.orEmpty())
            .put("travels", JSONArray(travelLines))
            .put("billCount", bills.size)
            .put("bills", JSONArray(billLines))
            .put("customTopics", JSONArray(customTopics))
            .put("topicBriefings", topicJson)
            .put("pendingProposals", pendingCount)
            .put("activeTasks", activeTasks)
            .put("body", digestBody)
            .toString()
        val title = "${period.label} · ${localDate.monthValue}月${localDate.dayOfMonth}日"
        val dedup = if (bypassCooldown) {
            "digest:${period.name.lowercase()}:$localDate:manual:$nowMs"
        } else {
            "digest:${period.name.lowercase()}:$localDate"
        }
        val draft = ProactiveProposalDraft(
            dedupKey = dedup,
            category = ProactiveProposalCategory.DIGEST,
            urgency = ProactiveProposalUrgency.NORMAL,
            title = title,
            shortSummary = shortSummary,
            actionType = ProactiveActions.ACTION_OPEN_DIGEST,
            actionPayloadJson = payload,
            ttlMs = 16L * 60L * 60L * 1_000L,
            cooldownMs = if (bypassCooldown) 0L else 12L * 60L * 60L * 1_000L,
        )
        currentCoroutineContext().ensureActive()
        val submitResult = repository.submit(draft, allowHeadsUpNotification = false)
        val proposal = submitResult.proposal ?: return null
        currentCoroutineContext().ensureActive()
        val delivery = digestDelivery ?: return proposal
        val chatWritten = !channel.writesToDigestChat || tryProactiveSource {
            delivery.deliverToDedicatedChat(period, title, digestBody, nowMs)
        }.getOrDefault(false)
        currentCoroutineContext().ensureActive()
        if (submitResult.deliveryMode == ProactiveDeliveryMode.HEADS_UP) {
            tryProactiveSource {
                delivery.postDigestNotification(
                    period = period,
                    title = period.notificationTitle,
                    summary = shortSummary,
                    fullBody = digestBody,
                    openDigestChat = channel.writesToDigestChat,
                )
            }
        }
        // An automatic scan can replay its durable card. A manual refresh has no stable retry key.
        if (!bypassCooldown && !chatWritten) throw java.io.IOException("Digest chat write not confirmed")
        return proposal
    }

    /** Complete a scheduled chat write interrupted after proposal insertion, using the original body. */
    internal suspend fun recoverDigestChat(period: ProactiveDigestPeriod, nowMs: Long): Boolean {
        val settings = repository.governanceEngine().settings()
        if (!settings.enabled || !settings.digestDeliveryChannel.writesToDigestChat) return false
        val day = Instant.ofEpochMilli(nowMs).atZone(zoneId()).toLocalDate().toString()
        val row = repository.latestDigest("digest:${period.name.lowercase()}:$day") ?: return false
        if (row.status != ProactiveProposalStatus.PENDING.name || row.expiresAt?.let { it <= nowMs } == true) return false
        val payload = parseProposalPayload(row.category, row.actionPayloadJson) ?: return false
        val requestedAt = payload.optLong("chatRequestedAt", -1L)
        if (requestedAt !in 0L..nowMs || payload.optString("period") != period.name || payload.optString("date") != day) {
            return false
        }
        val body = payload.optString("body").takeIf { it.isNotBlank() } ?: return false
        val delivery = digestDelivery ?: return false
        currentCoroutineContext().ensureActive()
        if (!delivery.deliverToDedicatedChat(period, row.title, body, requestedAt)) {
            throw java.io.IOException("Digest chat recovery not confirmed")
        }
        return true
    }

    companion object {
        const val MEETING_LOOKAHEAD_MS = 35L * 60L * 1_000L
        const val TRAVEL_LOOKAHEAD_MS = 130L * 60L * 1_000L
        const val BILL_LOOKBACK_MS = 24L * 60L * 60L * 1_000L
        const val DAY_MS = 24L * 60L * 60L * 1_000L
    }
}
