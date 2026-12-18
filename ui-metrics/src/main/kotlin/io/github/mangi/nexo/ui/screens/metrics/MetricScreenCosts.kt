package io.github.mangi.nexo.ui.screens.metrics

import io.github.zhh_lgtm.nexo.metrics.AgentMetricsActivity
import io.github.zhh_lgtm.nexo.metrics.MetricExchange
import io.github.zhh_lgtm.nexo.metrics.ModelCostRankRow
import io.github.zhh_lgtm.nexo.metrics.computeModelCostRanking
import io.github.zhh_lgtm.nexo.metrics.estimateCacheSavingsCny
import java.time.LocalDate

data class MetricScreenCosts(
    val labels: Map<String, String> = emptyMap(),
    val buckets: Map<Int, Double> = emptyMap(),
    val ranking: List<ModelCostRankRow> = emptyList(),
    val cacheSavingsCny: Double = 0.0,
    val todayFallbackCny: Double = 0.0,
    val monthFallbackCny: Double = 0.0,
)

fun projectMetricCosts(
    data: MetricScreenData,
    providerNames: Map<String, String>,
    exchange: MetricExchange,
    today: LocalDate,
): MetricScreenCosts {
    val filtered = data.filtered
    val modelsByRun = data.modelsByRun
    val timeline = data.timeline
    val costLabels = hashMapOf<String, String>()
    val costNums = hashMapOf<String, Double>()
    for (run in filtered) {
        val runModels = modelsByRun[run.recordId].orEmpty()
        if (runModels.isEmpty()) continue
        val est = runCatching { exchange.estimate(runModels) }.getOrNull()
        est?.amount?.let { amount ->
            costLabels[run.recordId] = cnyAmountText(amount) + if (est.complete) "" else " · 部分"
            costNums[run.recordId] = amount.toDouble()
        }
    }
    val zone = java.time.ZoneId.systemDefault()
    val bucketCosts = hashMapOf<Int, Double>()
    timeline.buckets.forEachIndexed { idx, bucket ->
        val bStart = bucket.start.atZone(zone).toInstant().toEpochMilli()
        val bEnd = bucket.endExclusive.atZone(zone).toInstant().toEpochMilli()
        var sum = 0.0
        for (run in filtered) {
            if (metricRunStartedInWindow(run, bStart, bEnd)) {
                sum += costNums[run.recordId] ?: 0.0
            }
        }
        if (sum > 0.0) bucketCosts[idx] = sum
    }
    fun rate(currency: String) = exchange.current(currency)?.multiplier?.toDouble()
    val firstOfMonth = today.withDayOfMonth(1)
    var daily = 0.0
    var monthly = 0.0
    for (run in filtered) {
        val date = AgentMetricsActivity.knownDate(run.startedAt) ?: continue
        val amount = costNums[run.recordId] ?: continue
        if (date == today) daily += amount
        if (!date.isBefore(firstOfMonth)) monthly += amount
    }
    return MetricScreenCosts(
        costLabels, bucketCosts,
        computeModelCostRanking(::rate, data.selectedModels, providerNames),
        estimateCacheSavingsCny(::rate, data.selectedModels),
        daily, monthly,
    )
}
