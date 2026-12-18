package io.github.mangi.nexo.ui.screens.metrics

import io.github.zhh_lgtm.nexo.metrics.MetricPrice
import io.github.zhh_lgtm.nexo.metrics.PriceModel
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTokenPricingScreenStateTest {
    @Test fun emptyStateIsSuppressedWhileLoadingOrAfterLoadFailure() {
        assertFalse(shouldShowTokenPricingEmptyState(modelsEmpty = true, loading = true, failed = false))
        assertFalse(shouldShowTokenPricingEmptyState(modelsEmpty = true, loading = false, failed = true))
        assertFalse(shouldShowTokenPricingEmptyState(modelsEmpty = false, loading = false, failed = false))
        assertTrue(shouldShowTokenPricingEmptyState(modelsEmpty = true, loading = false, failed = false))
    }

    @Test fun configuredNamesWinAndPricesRemainSearchableAcrossProviders() {
        val price = AgentTokenPrice.create("CNY", "1", "2")
        val cloud = PriceModel("p", "shared", "Text", "Alpha")
        val local = PriceModel("q", "shared", "Text", "Bravo")
        val prices = listOf(MetricPrice("q", "shared", price), MetricPrice("r", "old", price))
        val models = pricingModels(listOf(cloud, local), prices, emptySet(), "")
        assertEquals(listOf(local, PriceModel("r", "old", "old", "r"), cloud), models)
        assertEquals(listOf(cloud), pricingModels(listOf(cloud, local), prices, emptySet(), " ALPHA "))
        assertEquals(cloud, pricingModels(listOf(cloud, local), prices, setOf("p" to "shared"), "").first())
    }
}
