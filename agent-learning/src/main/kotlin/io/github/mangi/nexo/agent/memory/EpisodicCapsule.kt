package io.github.mangi.nexo.agent.memory

enum class EpisodicSignalCategory(val wire: String, val labelZh: String) {
    NOTIFICATION_DIGEST("notification_digest", "通知摘要"),
    NOTEBOOK_TRANSCRIPT("notebook_transcript", "笔记灵感"),
    PROACTIVE_PROPOSAL("proactive_proposal", "主动感知"),
    CALENDAR_TRAVEL("calendar_travel", "日程出行"),
    ;

    companion object {
        fun fromWire(value: String?): EpisodicSignalCategory? =
            if (value.isNullOrBlank()) null
            else entries.firstOrNull { it.wire.equals(value.trim(), ignoreCase = true) || it.name.equals(value.trim(), ignoreCase = true) }
    }
}

data class EpisodicSignal(
    val id: String,
    val category: EpisodicSignalCategory,
    val timestampMs: Long,
    val title: String,
    val text: String,
    val entities: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val sourceLabel: String = "",
)

fun interface EpisodicSignalSource {
    suspend fun collect(fromMs: Long, toMs: Long): List<EpisodicSignal>
}

data class EpisodicCapsule(
    val capsuleKey: String,
    val dateIso: String,
    val category: EpisodicSignalCategory,
    val topic: String,
    val summary: String,
    val entities: List<String>,
    val tags: List<String>,
    val rangeStartMs: Long,
    val rangeEndMs: Long,
    val signalCount: Int,
    val entryId: String? = null,
)

data class EpisodicSynthesisReport(
    val enabled: Boolean,
    val signalsCollected: Int,
    val capsulesCreated: Int,
    val capsulesSkippedDuplicate: Int,
    val capsulesRedacted: Int,
    val embeddingsIndexed: Int,
    val capsules: List<EpisodicCapsule> = emptyList(),
)
