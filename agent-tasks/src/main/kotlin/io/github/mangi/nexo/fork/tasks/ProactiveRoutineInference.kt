package io.github.mangi.nexo.fork.tasks

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONObject

data class RoutineObservation(
    val patternKey: String,
    val label: String,
    val timestampMs: Long,
)

data class DetectedRoutine(
    val patternKey: String,
    val label: String,
    val timeBucket: Int,
    val typicalHour: Int,
    val typicalMinute: Int,
    val occurrences: Int,
)

/**
 * Zero-LLM deterministic offline routine inference.
 * Scans recent manual task runs and app-open history, clustering events into 2-hour time buckets
 * across distinct calendar days. Patterns repeating >= [MIN_OCCURRENCES] times emit a concise
 * `ROUTINE` proposal ("发现高频习惯 · 建为自动任务").
 */
object ProactiveRoutineInference {
    const val MIN_OCCURRENCES = 3
    private const val BUCKET_HOURS = 2

    fun detectRoutines(
        observations: List<RoutineObservation>,
        existingNormalizedLabels: Set<String> = emptySet(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        minOccurrences: Int = MIN_OCCURRENCES,
    ): List<DetectedRoutine> {
        if (observations.size < minOccurrences) return emptyList()
        data class BucketKey(val patternKey: String, val bucket: Int)
        data class DaySample(val day: LocalDate, val minuteOfDay: Int, val label: String)

        val grouped = linkedMapOf<BucketKey, MutableMap<LocalDate, DaySample>>()
        for (obs in observations) {
            val key = obs.patternKey.trim()
            val label = obs.label.trim()
            if (key.isEmpty() || label.isEmpty()) continue
            if (label.lowercase() in existingNormalizedLabels || key.lowercase() in existingNormalizedLabels) {
                continue
            }
            val zdt = Instant.ofEpochMilli(obs.timestampMs).atZone(zoneId)
            val bucket = zdt.hour / BUCKET_HOURS
            val day = zdt.toLocalDate()
            val minuteOfDay = zdt.hour * 60 + zdt.minute
            val bucketMap = grouped.getOrPut(BucketKey(key, bucket)) { linkedMapOf() }
            // Deduplicate multiple occurrences on the same day so only genuine multi-day habits match.
            if (day !in bucketMap) {
                bucketMap[day] = DaySample(day, minuteOfDay, label)
            }
        }

        return grouped.entries
            .filter { (_, daySamples) -> daySamples.size >= minOccurrences }
            .map { (bucketKey, daySamples) ->
                val samples = daySamples.values.toList()
                val avgMinute = samples.map { it.minuteOfDay }.sorted()[samples.size / 2]
                DetectedRoutine(
                    patternKey = bucketKey.patternKey,
                    label = samples.first().label,
                    timeBucket = bucketKey.bucket,
                    typicalHour = (avgMinute / 60).coerceIn(0, 23),
                    typicalMinute = (avgMinute % 60).coerceIn(0, 59),
                    occurrences = samples.size,
                )
            }
            .sortedByDescending { it.occurrences }
            .distinctBy { it.patternKey }
            .take(3)
    }

    fun toProposalDraft(routine: DetectedRoutine): ProactiveProposalDraft {
        val timeLabel = "%02d:%02d".format(routine.typicalHour, routine.typicalMinute)
        val payload = JSONObject()
            .put("patternKey", routine.patternKey)
            .put("label", routine.label)
            .put("hour", routine.typicalHour)
            .put("minute", routine.typicalMinute)
            .put("occurrences", routine.occurrences)
            .toString()
        return ProactiveProposalDraft(
            dedupKey = "routine:${routine.patternKey}:${routine.timeBucket}",
            category = ProactiveProposalCategory.ROUTINE,
            urgency = ProactiveProposalUrgency.LOW,
            title = "高频习惯 · ${routine.label.take(10)}",
            shortSummary = "$timeLabel · 可建任务".take(12),
            actionType = ProactiveActions.ACTION_CREATE_ROUTINE_TASK,
            actionPayloadJson = payload,
            ttlMs = 7L * 24L * 60L * 60L * 1_000L,
            cooldownMs = 7L * 24L * 60L * 60L * 1_000L,
        )
    }

    fun normalizeExistingRoutineLabels(title: String): Set<String> {
        val raw = title.trim()
        if (raw.isEmpty()) return emptySet()
        val stripped = raw
            .removePrefix("习惯提醒 · ")
            .removePrefix("习惯提醒·")
            .removePrefix("习惯提醒 ")
            .trim()
        return buildSet {
            add(raw.lowercase())
            if (stripped.isNotEmpty()) add(stripped.lowercase())
        }
    }
}
