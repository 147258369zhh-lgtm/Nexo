package io.github.mangi.nexo.fork.tasks

data class UpcomingMeetingItem(
    val id: String,
    val title: String,
    val startAtMs: Long,
    val location: String = "",
)

data class UpcomingTravelItem(
    val id: String,
    val title: String,
    val number: String,
    val departAtMs: Long,
    val origin: String = "",
    val destination: String = "",
)

data class UpcomingBillItem(
    val id: String,
    val label: String,
    val amountText: String = "",
    val dueAtMs: Long? = null,
)

enum class ProactiveDigestPeriod(
    val label: String,
    val notificationTitle: String,
) {
    MORNING("早报", "早安简报"),
    EVENING("晚报", "晚安简报"),
}

data class DigestTopicHighlight(
    val title: String,
    val snippet: String = "",
    val url: String = "",
    val media: List<DigestMediaReference> = emptyList(),
)

/** References remain in the proposal payload so consumers can render them when supported. */
data class DigestMediaReference(
    val type: DigestMediaType,
    val uri: String,
    val title: String = "",
    val mimeType: String = "",
)

enum class DigestMediaType { IMAGE, CHART, LINK, ATTACHMENT }

data class DigestTopicBriefing(
    val topic: String,
    val highlights: List<DigestTopicHighlight> = emptyList(),
    val fallbackNote: String? = null,
) {
    companion object {
        const val OFFLINE_FALLBACK_NOTE = "离线或暂未获取到最新联网摘要，可稍后在对话中继续检索"

        fun offlineFallback(topic: String): DigestTopicBriefing =
            DigestTopicBriefing(topic = topic, fallbackNote = OFFLINE_FALLBACK_NOTE)
    }
}

interface DigestTopicBriefingProvider {
    suspend fun fetchBriefings(topics: List<String>, nowMs: Long): List<DigestTopicBriefing>
}

interface ProactiveDigestDelivery {
    /** Only legacy destinations may request a dedicated conversation. */
    val supportsDedicatedChat: Boolean get() = true

    suspend fun deliverToDedicatedChat(
        period: ProactiveDigestPeriod,
        title: String,
        markdownBody: String,
        nowMs: Long,
    ): Boolean

    fun postDigestNotification(
        period: ProactiveDigestPeriod,
        title: String,
        summary: String,
        fullBody: String,
        openDigestChat: Boolean,
    ): Boolean
}

interface ProactiveContextDataSource {
    suspend fun upcomingMeetings(nowMs: Long, horizonMs: Long): List<UpcomingMeetingItem>
    suspend fun upcomingTravels(nowMs: Long, horizonMs: Long): List<UpcomingTravelItem>
    suspend fun upcomingBills(nowMs: Long, lookbackMs: Long): List<UpcomingBillItem>
    suspend fun activeTaskCount(): Int
    suspend fun todayCompletedRecap(nowMs: Long): List<String> = emptyList()
}
