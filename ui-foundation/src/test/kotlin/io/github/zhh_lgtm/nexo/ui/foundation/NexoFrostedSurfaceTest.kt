package io.github.zhh_lgtm.nexo.ui.foundation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NexoFrostedSurfaceTest {
    @Test
    fun dialogOpacityStillAdjustsTheMaskAndStaysTranslucent() {
        assertEquals(0.34f, frostedSurfaceMaskAlpha(true, 0.5f), 0.001f)
        assertEquals(0.44f, frostedSurfaceMaskAlpha(false, 0.5f), 0.001f)
        assertEquals(0.96f, frostedSurfaceMaskAlpha(true, 1.45f), 0.001f)
        assertEquals(0.96f, frostedSurfaceMaskAlpha(false, 1.45f), 0.001f)
    }

    @Test
    fun fallbackMaskIsMoreOpaqueWhenBackdropIsUnavailable() {
        val live = frostedSurfaceMaskAlpha(hasBackdrop = true)
        val fallback = frostedSurfaceMaskAlpha(hasBackdrop = false)
        assertEquals(0.68f, live, 0.001f)
        assertEquals(0.88f, fallback, 0.001f)
        assertTrue(fallback > live)
    }
}
