package io.github.mangi.nexo.agent.runtime

import androidx.room.Embedded

data class HardwareRow(
    @Embedded val sample: LocalModelMetricEntity,
    val sampleCount: Long,
    val decodeSum: Double?, val decodeCount: Long,
    val firstSum: Double?, val firstCount: Long,
    val loadSum: Double?, val loadCount: Long,
    val prefillSum: Double?, val prefillCount: Long,
    val hitSum: Double?, val hitCount: Long,
)

data class HardwareHistory(
    val count: Long = 0,
    val recent: List<LocalModelMetricSample> = emptyList(),
    val decode: Double? = null,
    val firstTokenMs: Long? = null,
    val loadMs: Long? = null,
    val prefill: Double? = null,
    val cacheHitPercent: Double? = null,
) {
    companion object {
        /** Detail and conversation already own their request samples. Use the same validity rules as SQL. */
        fun fromSamples(samples: List<LocalModelMetricSample>): HardwareHistory {
            fun average(metric: (LocalModelMetricSample) -> Double?) =
                samples.mapNotNull(metric).takeIf { it.isNotEmpty() }?.average()
            return HardwareHistory(
                count = samples.size.toLong(),
                recent = samples.take(4),
                decode = average { it.metrics.tokensPerSecond?.takeIf { rate -> rate > 0.0 } },
                firstTokenMs = average { it.metrics.firstTokenMs?.takeIf { ms -> ms >= 0 }?.toDouble() }?.toLong(),
                loadMs = average { it.metrics.loadMs?.takeIf { ms -> ms > 0 }?.toDouble() }?.toLong(),
                prefill = average {
                    val prompt = it.metrics.promptTokens?.takeIf { n -> n > 0 } ?: return@average null
                    val ms = it.metrics.prefillMs?.takeIf { n -> n > 0 } ?: return@average null
                    prompt * 1000.0 / ms
                },
                cacheHitPercent = average {
                    val prompt = it.metrics.promptTokens?.takeIf { n -> n > 0 } ?: return@average null
                    val hits = it.metrics.promptCacheHitTokens?.takeIf { n -> n >= 0 } ?: return@average null
                    (hits * 100.0 / prompt).coerceIn(0.0, 100.0)
                },
            )
        }
    }
}

internal fun hardwareHistoryFromRows(batches: List<List<HardwareRow>>): HardwareHistory {
    val totals = batches.mapNotNull { it.firstOrNull() }
    fun average(sum: (HardwareRow) -> Double?, count: (HardwareRow) -> Long): Double? {
        val valid = totals.sumOf(count)
        return if (valid == 0L) null else totals.sumOf { sum(it) ?: 0.0 } / valid
    }
    return HardwareHistory(
        count = totals.sumOf { it.sampleCount },
        recent = batches.flatten().map { it.sample }
            .sortedWith(compareByDescending<LocalModelMetricEntity> { it.completedAt }.thenByDescending { it.sampleId })
            .take(4).map { it.toSample() },
        decode = average({ it.decodeSum }, { it.decodeCount }),
        firstTokenMs = average({ it.firstSum }, { it.firstCount })?.toLong(),
        loadMs = average({ it.loadSum }, { it.loadCount })?.toLong(),
        prefill = average({ it.prefillSum }, { it.prefillCount }),
        cacheHitPercent = average({ it.hitSum }, { it.hitCount }),
    )
}
