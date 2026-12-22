package io.github.mangi.nexo.ui.layout

import androidx.compose.ui.unit.Density
import io.github.zhh_lgtm.nexo.ui.foundation.isWideScreen
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptivePageLayoutTest {
    @Test
    fun wideScreenDecisionUsesTheProvidedUnscaledDensity() {
        val widthPx = 1200

        assertTrue(isWideScreen(widthPx, Density(density = 2f)))
        assertFalse(isWideScreen(widthPx, Density(density = 2.2f)))
    }
}
