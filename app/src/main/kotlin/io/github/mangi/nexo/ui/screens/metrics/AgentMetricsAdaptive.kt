package io.github.mangi.nexo.ui.screens.metrics

import io.github.zhh_lgtm.nexo.metrics.AgentMetricsTime
import io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics
import io.github.zhh_lgtm.nexo.metrics.MetricModel
import io.github.zhh_lgtm.nexo.metrics.MetricOverview
import io.github.zhh_lgtm.nexo.metrics.MetricRun
import io.github.mangi.nexo.agent.runtime.*
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.DayOfWeek
import java.time.temporal.ChronoUnit

/** Sum only reported samples; preserve null when none were reported. */
internal fun metricKnownSum(metrics: List<AgentRunMetrics>, field: (AgentRunMetrics) -> Long?): Long? =
    metrics.mapNotNull(field).takeIf { it.isNotEmpty() }?.sum()

internal data class MetricBucketModelSpeed(
    val providerId: String,
    val modelId: String,
    val modelName: String,
    val runs: Int,
    val outputTokens: Long,
    val durationMs: Long,
    val tokensPerSec: Double,
) {
    val displayName: String get() = modelName.ifBlank { modelId }.ifBlank { "未知模型" }
}

internal data class MetricTimelineBucket(
    val start: LocalDateTime, val endExclusive: LocalDateTime, val runs: Int,
    val input: Long?, val output: Long?, val tokens: Long?, val incomplete: Boolean,
    val displayLabel: String = "",
    val activeWithoutSample: Boolean = false,
    val tokensPerSec: Double? = null,
    val peakTokensPerSec: Double? = null,
    val durationMs: Long = 0L,
    val models: List<MetricBucketModelSpeed> = emptyList(),
) {
    val label: String get() = if(displayLabel.isNotBlank()) displayLabel else if (start.toLocalDate() == endExclusive.minusNanos(1).toLocalDate()) {
        if (start.toLocalTime() != java.time.LocalTime.MIDNIGHT || endExclusive.hour != 0) "%02d时".format(start.hour)
        else "${start.monthValue}/${start.dayOfMonth}"
    } else "${start.monthValue}/${start.dayOfMonth}"
}
internal data class MetricTimeline(val granularity: String, val buckets: List<MetricTimelineBucket>)

internal fun metricRunStartedInWindow(run: MetricRun, start: Long, endExclusive: Long): Boolean =
    AgentMetricsTime.known(run.startedAt)?.let { it >= start && it < endExclusive } == true

/** Uses retained, selected records, never the wall clock or a fabricated seven-day window. */
internal fun adaptiveMetricTimeline(
    records: List<MetricRun>,
    usages: Map<String, List<AgentRunMetrics>> = emptyMap(),
    zone: ZoneId = ZoneId.systemDefault(),
    requestDurationByRun: Map<String, Long> = emptyMap(),
    modelsByRun: Map<String, List<MetricModel>> = emptyMap(),
): MetricTimeline {
    val dated = records.mapNotNull { run -> AgentMetricsTime.known(run.startedAt)?.let {
        Instant.ofEpochMilli(it).atZone(zone).toLocalDateTime() to run
    } }
    val earliest = dated.minOfOrNull { it.first } ?: return MetricTimeline("暂无时间记录", emptyList())
    val latest = dated.maxOf { (started, run) ->
        val end = run.completedAt?.let(AgentMetricsTime::known)
            ?: run.updatedAt.let(AgentMetricsTime::known)
        end?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDateTime() }
            ?.takeIf { !it.isBefore(started) } ?: started
    }
    val minutes = ChronoUnit.MINUTES.between(earliest, latest)
    val days = ChronoUnit.DAYS.between(earliest.toLocalDate(), latest.toLocalDate()) + 1
    // Keep short sessions legible without pretending that an aggregate is a per-minute sample.
    val mode = when {
        minutes <= 30 -> 0
        minutes <= 120 -> 1
        minutes <= 720 -> 2
        minutes <= 2880 -> 3
        days <= 31 -> 4
        days <= 366 -> 5
        else -> 6
    }
    val start = when (mode) {
        0 -> earliest.withSecond(0).withNano(0)
        1 -> earliest.withMinute(earliest.minute / 5 * 5).withSecond(0).withNano(0)
        2 -> earliest.withMinute(earliest.minute / 30 * 30).withSecond(0).withNano(0)
        3 -> earliest.withMinute(0).withSecond(0).withNano(0)
        5 -> earliest.toLocalDate().with(DayOfWeek.MONDAY).atStartOfDay()
        6 -> earliest.toLocalDate().withDayOfMonth(1).atStartOfDay()
        else -> earliest.toLocalDate().atStartOfDay()
    }
    // A record database can span years; cap chart density while preserving calendar boundaries.
    val monthStride = if (mode == 6) (ChronoUnit.MONTHS.between(start, latest).toInt() / 30 + 1) else 1
    fun next(value: LocalDateTime) = when (mode) {
        0 -> value.plusMinutes(1); 1 -> value.plusMinutes(5); 2 -> value.plusMinutes(30)
        3 -> value.plusHours(1); 4 -> value.plusDays(1); 5 -> value.plusWeeks(1)
        else -> value.plusMonths(monthStride.toLong())
    }
    // An end exactly on a boundary belongs to the preceding interval; a start at that
    // boundary still needs its own bucket.
    val latestStart = dated.maxOf { it.first }
    val boundaries = generateSequence(start, ::next).takeWhile { it.isBefore(latest) || !it.isAfter(latestStart) }.toList()
    val grouped = dated.groupBy { (time, _) -> when (mode) {
        0 -> time.withSecond(0).withNano(0)
        1 -> time.withMinute(time.minute / 5 * 5).withSecond(0).withNano(0)
        2 -> time.withMinute(time.minute / 30 * 30).withSecond(0).withNano(0)
        3 -> time.withMinute(0).withSecond(0).withNano(0)
        4 -> time.toLocalDate().atStartOfDay()
        5 -> time.toLocalDate().with(DayOfWeek.MONDAY).atStartOfDay()
        else -> start.plusMonths((ChronoUnit.MONTHS.between(start, time) / monthStride * monthStride))
    } }
    val intervals = dated.map { (started, run) ->
        val end = run.completedAt?.let(AgentMetricsTime::known) ?: run.updatedAt.let(AgentMetricsTime::known)
        started to (end?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDateTime() }
            ?.takeIf { !it.isBefore(started) } ?: started)
    }.sortedBy { it.first }
    var intervalIndex = 0
    var furthestEnd: LocalDateTime? = null
    val buckets = boundaries.map { boundary ->
        val runs = grouped[boundary].orEmpty().map { it.second }
        val samples = runs.flatMap { usages[it.recordId] ?: listOf(it.metrics) }
        while (intervalIndex < intervals.size && intervals[intervalIndex].first.isBefore(boundary)) {
            val end = intervals[intervalIndex++].second
            if (furthestEnd?.let { end.isAfter(it) } != false) furthestEnd = end
        }
        val continuing = furthestEnd?.isAfter(boundary) == true
        val speedSamples = if (runs.isEmpty()) emptyList() else runs.mapNotNull { run ->
            val runOut = metricKnownSum(usages[run.recordId] ?: listOf(run.metrics)) {
                it.billableOutputTokens ?: it.outputTokens
            }?.takeIf { it > 0L } ?: return@mapNotNull null
            val runDurMs = requestDurationByRun[run.recordId]?.takeIf { it > 0L }
                ?: run.durationMs.takeIf { it > 0L }
                ?: return@mapNotNull null
            Triple(run, runOut, runDurMs)
        }
        val bucketDurationMs = speedSamples.sumOf { it.third }
        val bucketTokensPerSec = speedSamples.takeIf { it.isNotEmpty() }?.let { pairs ->
            val totalOut = pairs.sumOf { it.second }
            val totalMs = pairs.sumOf { it.third }
            if (totalMs > 0L) totalOut * 1000.0 / totalMs else null
        }
        val bucketPeakTokensPerSec = speedSamples.takeIf { it.isNotEmpty() }?.maxOf { (_, out, dur) ->
            out * 1000.0 / dur
        }
        val bucketModelSpeeds = if (speedSamples.isEmpty()) {
            emptyList()
        } else {
            data class ModelAccum(
                val providerId: String,
                val modelId: String,
                var modelName: String,
                val runIds: MutableSet<String> = linkedSetOf(),
                var outputTokens: Long = 0L,
                var durationMs: Long = 0L,
            )
            val accum = linkedMapOf<Pair<String, String>, ModelAccum>()
            fun addSlice(providerId: String, modelId: String, modelName: String, runId: String, out: Long, durMs: Long) {
                if (out <= 0L || durMs <= 0L) return
                val key = providerId to modelId
                val entry = accum.getOrPut(key) {
                    ModelAccum(providerId = providerId, modelId = modelId, modelName = modelName)
                }
                if (entry.modelName.isBlank() && modelName.isNotBlank()) entry.modelName = modelName
                entry.runIds += runId
                entry.outputTokens += out
                entry.durationMs += durMs
            }
            for ((run, runOut, runDurMs) in speedSamples) {
                val runModels = modelsByRun[run.recordId].orEmpty()
                if (runModels.isEmpty()) {
                    addSlice(
                        providerId = run.providerId,
                        modelId = run.modelId,
                        modelName = run.modelName.ifBlank { run.modelId },
                        runId = run.recordId,
                        out = runOut,
                        durMs = runDurMs,
                    )
                } else {
                    val withOutput = runModels.mapNotNull { m ->
                        val mOut = (m.metrics.billableOutputTokens ?: m.metrics.outputTokens)?.takeIf { it > 0L }
                            ?: return@mapNotNull null
                        m to mOut
                    }
                    val sumOut = withOutput.sumOf { it.second }
                    if (withOutput.isNotEmpty() && sumOut > 0L) {
                        for ((m, mOut) in withOutput) {
                            val shareMs = (runDurMs.toDouble() * mOut.toDouble() / sumOut.toDouble())
                                .toLong()
                                .coerceAtLeast(1L)
                            addSlice(
                                providerId = m.providerId,
                                modelId = m.modelId,
                                modelName = m.name.ifBlank { m.modelId },
                                runId = run.recordId,
                                out = mOut,
                                durMs = shareMs,
                            )
                        }
                    } else {
                        val primary = runModels.first()
                        addSlice(
                            providerId = primary.providerId,
                            modelId = primary.modelId,
                            modelName = primary.name.ifBlank { primary.modelId },
                            runId = run.recordId,
                            out = runOut,
                            durMs = runDurMs,
                        )
                    }
                }
            }
            accum.values.mapNotNull { item ->
                if (item.durationMs <= 0L) return@mapNotNull null
                MetricBucketModelSpeed(
                    providerId = item.providerId,
                    modelId = item.modelId,
                    modelName = item.modelName.ifBlank { item.modelId },
                    runs = item.runIds.size,
                    outputTokens = item.outputTokens,
                    durationMs = item.durationMs,
                    tokensPerSec = item.outputTokens * 1000.0 / item.durationMs,
                )
            }.sortedWith(
                compareByDescending<MetricBucketModelSpeed> { it.outputTokens }
                    .thenByDescending { it.tokensPerSec },
            )
        }
        MetricTimelineBucket(boundary, next(boundary), runs.size,
            if(runs.isEmpty()) null else metricKnownSum(samples, ::metricReportedInput),
            if(runs.isEmpty()) null else metricKnownSum(samples) { it.billableOutputTokens ?: it.outputTokens },
            if(runs.isEmpty()) null else metricKnownSum(samples) { it.reportedTotalTokens() }, samples.any { !it.usageComplete },
            displayLabel = when {
                mode <= 2 -> boundary.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
                mode == 3 -> boundary.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
                mode == 6 -> boundary.format(java.time.format.DateTimeFormatter.ofPattern("yy/MM"))
                mode == 5 && earliest.year != latest.year -> boundary.format(java.time.format.DateTimeFormatter.ofPattern("yy/M/d"))
                else -> ""
            },
            activeWithoutSample = continuing && runs.isEmpty(),
            tokensPerSec = bucketTokensPerSec,
            peakTokensPerSec = bucketPeakTokensPerSec,
            durationMs = bucketDurationMs,
            models = bucketModelSpeeds,
        )
    }
    return MetricTimeline(when(mode) {
        0 -> "按分钟"; 1 -> "每 5 分钟"; 2 -> "每 30 分钟"; 3 -> "按小时"
        4 -> if (days <= 7) "周视图 · 按天" else "月视图 · 按天"
        5 -> "按自然周"; else -> if(monthStride == 1) "按自然月" else "每 $monthStride 个月"
    }, buckets)
}

/** Parent model ledgers replace only root aggregate usage; children always remain independent. */
internal fun metricScopedModels(overview: MetricOverview): List<MetricModel> =
    overview.models.ifEmpty { listOf(MetricModel(overview.run.recordId, -1,
        overview.run.providerId, overview.run.modelId, overview.run.modelName, overview.run.metrics)) } +
        overview.children.map { it.asModel() }


/** A missing cache component never becomes a reported zero in the hit-rate denominator. */
internal fun metricCacheHitRate(metrics: List<AgentRunMetrics>): Double? {
    val pairs = metrics.mapNotNull { usage ->
        val read = usage.cacheReadTokens ?: usage.cachedTokens ?: return@mapNotNull null
        val input = metricReportedInput(usage)
        input?.takeIf { it > 0L && read <= it }?.let { read to it }
    }
    return pairs.takeIf { it.isNotEmpty() }?.let { it.sumOf { pair -> pair.first } * 100.0 / it.sumOf { pair -> pair.second } }
}


/** Provider-normalized billing input includes cache reads and writes when all components are known. */
internal fun metricReportedInput(usage: AgentRunMetrics): Long? {
    val uncached = usage.uncachedInputTokens ?: return usage.inputTokens
    val read = usage.cacheReadTokens ?: return usage.inputTokens
    val write = usage.cacheWriteTokens ?: return usage.inputTokens
    return uncached + read + write
}

/**
 * Computes a clean human-readable Y-axis ceiling (1 / 2 / 2.5 / 5 / 10 × 10^n) tightly fitted above [rawMax]
 * so bars occupy ~75%–92% of chart height instead of being squashed at the bottom.
 */
internal fun niceAxisCeiling(rawMax: Long): Long {
    if (rawMax <= 0L) return 1L
    if (rawMax <= 5L) return rawMax.coerceAtLeast(2L)
    if (rawMax <= 10L) return 10L
    var magnitude = 1L
    while (magnitude <= rawMax / 10L) {
        magnitude *= 10L
    }
    val normalized = rawMax.toDouble() / magnitude.toDouble()
    val multiplier = when {
        normalized <= 1.0 -> 1.0
        normalized <= 1.2 -> 1.2
        normalized <= 1.5 -> 1.5
        normalized <= 2.0 -> 2.0
        normalized <= 2.5 -> 2.5
        normalized <= 3.0 -> 3.0
        normalized <= 4.0 -> 4.0
        normalized <= 5.0 -> 5.0
        normalized <= 6.0 -> 6.0
        normalized <= 8.0 -> 8.0
        else -> 10.0
    }
    return kotlin.math.ceil(multiplier * magnitude).toLong().coerceAtLeast(rawMax)
}

/**
 * Formats a compact dynamic X-axis span summary based on the actual bucket range
 * (e.g. "10 分钟窗口", "45 分钟窗口", "3 小时窗口", "5 天窗口").
 */
internal fun dynamicAxisSpanLabel(buckets: List<MetricTimelineBucket>): String {
    if (buckets.isEmpty()) return "暂无时段"
    val first = buckets.first().start
    val last = buckets.last().endExclusive
    val totalMinutes = ChronoUnit.MINUTES.between(first, last).coerceAtLeast(1L)
    return when {
        totalMinutes < 60L -> "${totalMinutes} 分钟窗口"
        totalMinutes < 48L * 60L -> {
            val hours = (totalMinutes + 59L) / 60L
            "${hours} 小时窗口"
        }
        else -> {
            val days = ChronoUnit.DAYS.between(first.toLocalDate(), last.minusNanos(1).toLocalDate()) + 1L
            "${days} 天窗口"
        }
    }
}

/**
 * Pads ultra-short minute timelines (e.g. 1–5 active minutes) up to a balanced 6–10 minute X-axis window
 * without inventing any fake runs or tokens, so bars sit proportionally on a clean dynamic X-axis.
 */
internal fun padShortDisplayTimeline(timeline: MetricTimeline): MetricTimeline {
    val buckets = timeline.buckets
    if (buckets.isEmpty() || buckets.size >= 6) return timeline
    val stepMinutes = ChronoUnit.MINUTES.between(buckets.first().start, buckets.first().endExclusive)
    if (stepMinutes !in 1L..60L) return timeline
    val targetSlots = when {
        stepMinutes == 1L -> if (buckets.size <= 3) 6 else 10
        else -> 6
    }
    if (buckets.size >= targetSlots) return timeline
    val fmt = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
    val out = buckets.toMutableList()
    var cursor = buckets.last().endExclusive
    while (out.size < targetSlots) {
        val end = cursor.plusMinutes(stepMinutes)
        out += MetricTimelineBucket(
            start = cursor,
            endExclusive = end,
            runs = 0,
            input = null,
            output = null,
            tokens = null,
            incomplete = false,
            displayLabel = cursor.format(fmt),
            activeWithoutSample = false,
        )
        cursor = end
    }
    return timeline.copy(buckets = out)
}

internal data class AdaptiveYAxisScale(
    val ceiling: Long,
    val midValue: Long,
    val nonLinearSqrt: Boolean,
) {
    fun fraction(value: Long): Float {
        if (value <= 0L || ceiling <= 0L) return 0f
        val linear = (value.toDouble() / ceiling.toDouble()).coerceIn(0.0, 1.0)
        return if (nonLinearSqrt) kotlin.math.sqrt(linear).toFloat() else linear.toFloat()
    }
}

/** Returns plotted token total for a bucket, falling back cleanly to `bucket.tokens` when input/output breakdown is absent. */
internal fun bucketPlottedTokenTotal(bucket: MetricTimelineBucket): Long {
    val parts = (bucket.input ?: 0L) + (bucket.output ?: 0L)
    return maxOf(parts, bucket.tokens ?: 0L)
}

/**
 * Computes a dynamic Y-axis scale that prevents giant spikes from squashing normal time slots flat onto the 0 line.
 * When peak exceeds 10x the median active bucket, switches to an honest sqrt scale where `ceiling / 4` sits
 * mathematically at the exact 50% midpoint line (sqrt(0.25) = 0.5).
 */
internal fun computeAdaptiveYAxisScale(values: List<Long>): AdaptiveYAxisScale {
    val nonZero = values.filter { it > 0L }.sorted()
    val rawMax = nonZero.lastOrNull() ?: 0L
    val ceiling = niceAxisCeiling(rawMax)
    val median = if (nonZero.size >= 2) nonZero[nonZero.size / 2] else rawMax
    val useSqrt = nonZero.size >= 2 && median > 0L && rawMax > median * 10L
    val midValue = if (useSqrt) (ceiling / 4L).coerceAtLeast(1L) else (ceiling / 2L).coerceAtLeast(1L)
    return AdaptiveYAxisScale(ceiling = ceiling, midValue = midValue, nonLinearSqrt = useSqrt)
}

/**
 * Trims long dead zero-activity gaps from wide timelines (> 10 buckets) while keeping all active buckets
 * and at most 1 neighboring empty context bucket around each active burst, preventing empty slots from pushing data off-screen.
 */
internal fun compactActiveTimeline(timeline: MetricTimeline): MetricTimeline {
    val buckets = timeline.buckets
    if (buckets.size <= 10) return timeline
    val activeIndices = buckets.indices.filter { idx ->
        val b = buckets[idx]
        b.runs > 0 || b.activeWithoutSample || bucketPlottedTokenTotal(b) > 0L
    }
    if (activeIndices.isEmpty()) return timeline
    val emptyRatio = 1.0 - (activeIndices.size.toDouble() / buckets.size.toDouble())
    var maxGap = 0
    var curGap = 0
    for (b in buckets) {
        if (b.runs == 0 && !b.activeWithoutSample && bucketPlottedTokenTotal(b) == 0L) {
            curGap++
            if (curGap > maxGap) maxGap = curGap
        } else {
            curGap = 0
        }
    }
    if (emptyRatio <= 0.45 && maxGap <= 3) return timeline
    val keep = sortedSetOf<Int>()
    for (idx in activeIndices) {
        if (idx - 1 >= 0) keep += (idx - 1)
        keep += idx
        if (idx + 1 < buckets.size) keep += (idx + 1)
    }
    return timeline.copy(buckets = keep.map { buckets[it] })
}

/** Builds a fine-grained timeline focused exclusively on runs inside `[startMs, endMs)`. */
internal fun bucketSliceTimeline(
    records: List<MetricRun>,
    usages: Map<String, List<AgentRunMetrics>>,
    startMs: Long,
    endMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    requestDurationByRun: Map<String, Long> = emptyMap(),
    modelsByRun: Map<String, List<MetricModel>> = emptyMap(),
): MetricTimeline {
    val sliced = records.filter { metricRunStartedInWindow(it, startMs, endMs) }
    if (sliced.isEmpty()) return MetricTimeline("该时段无记录", emptyList())
    return adaptiveMetricTimeline(sliced, usages, zone, requestDurationByRun, modelsByRun)
}
