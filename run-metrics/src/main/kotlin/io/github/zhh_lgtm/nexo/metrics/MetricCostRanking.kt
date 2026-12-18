package io.github.zhh_lgtm.nexo.metrics

data class ModelCostRankRow(
    val providerId: String,
    val modelId: String,
    val displayName: String,
    val providerName: String,
    val cnyAmount: Double,
    val totalTokens: Long,
    val hasPrice: Boolean,
)

fun computeModelCostRanking(
    rate: (String) -> Double?,
    models: List<MetricModel>,
    providerNames: Map<String, String>,
): List<ModelCostRankRow> {
    return models
        .groupBy { it.providerId to it.modelId }
        .entries
        .map { (key, group) ->
            var sumCny = 0.0
            var anyPriced = false
            for (item in group) {
                val est = AgentTokenCostEstimator.estimate(item.metrics, item.price)
                if (est.amount != null && est.currency != null) {
                    anyPriced = true
                    val mult = if (est.currency.equals("CNY", ignoreCase = true)) {
                        1.0
                    } else {
                        rate(est.currency) ?: 7.2
                    }
                    sumCny += est.amount.toDouble() * mult
                }
            }
            val first = group.first()
            ModelCostRankRow(
                providerId = key.first,
                modelId = key.second,
                displayName = first.name.ifBlank { key.second },
                providerName = providerNames[key.first] ?: key.first,
                cnyAmount = sumCny,
                totalTokens = group.sumOf { it.metrics.reportedTotalTokens() ?: 0L },
                hasPrice = anyPriced,
            )
        }
        .sortedWith(compareByDescending<ModelCostRankRow> { it.cnyAmount }.thenByDescending { it.totalTokens })
}

fun estimateCacheSavingsCny(
    rate: (String) -> Double?,
    models: List<MetricModel>,
): Double {
    var savings = 0.0
    for (item in models) {
        val price = item.price ?: continue
        val readTokens = item.metrics.cacheReadTokens ?: item.metrics.cachedTokens ?: continue
        if (readTokens <= 0L) continue
        val inputRate = price.input.toDoubleOrNull() ?: continue
        val cacheRate = price.cacheRead?.toDoubleOrNull() ?: continue
        val diffPerMillion = (inputRate - cacheRate).coerceAtLeast(0.0)
        if (diffPerMillion <= 0.0) continue
        val savedNative = readTokens * diffPerMillion / 1_000_000.0
        val mult = if (price.currency.equals("CNY", ignoreCase = true)) {
            1.0
        } else {
            rate(price.currency) ?: 7.2
        }
        savings += savedNative * mult
    }
    return savings
}

data class MetricsBudgetSettings(
    val dailyLimitCny: Double? = null,
    val monthlyLimitCny: Double? = null,
    val warnPercent: Int = 80,
)

interface MetricsBudget {
    fun read(): MetricsBudgetSettings
    fun save(settings: MetricsBudgetSettings)
}

data class MetricBudgetSpend(val daily: Double = 0.0, val monthly: Double = 0.0)
