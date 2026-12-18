package io.github.mangi.nexo.ui.screens.metrics

import io.github.zhh_lgtm.nexo.metrics.PriceModel
import io.github.zhh_lgtm.nexo.metrics.MetricPrice

fun pricingModels(
    configured: List<PriceModel>,
    prices: List<MetricPrice>,
    customRules: Set<Pair<String, String>>,
    search: String,
): List<PriceModel> =
    (configured + prices.map { PriceModel(it.providerId, it.modelId, it.modelId, it.providerId) })
        .distinctBy { it.provider to it.model }
        .sortedWith(
            compareByDescending<PriceModel> { model ->
                (model.provider to model.model) in customRules ||
                    prices.any { it.providerId == model.provider && it.modelId == model.model }
            }.thenBy { it.providerName }.thenBy { it.name },
        )
        .filter { search.isBlank() || listOf(it.name, it.model, it.providerName).any { text -> text.contains(search.trim(), ignoreCase = true) } }

fun shouldShowTokenPricingEmptyState(modelsEmpty: Boolean, loading: Boolean, failed: Boolean): Boolean =
    modelsEmpty && !loading && !failed
