package io.github.mangi.nexo.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class EdgeBackdropTest {
    @Test fun bottomStripAlignsWithTheLastPixelAcrossInsetsAndResize() {
        assertEquals(-2600f, edgeTranslation(3168, 568f, true), 0f)
        assertEquals(-1440f, edgeTranslation(3168, 1728f, true), 0f)
        assertEquals(0f, edgeTranslation(480, 480f, true), 0f)
        assertEquals(0f, edgeTranslation(0, 128f, true), 0f)
        assertEquals(0f, edgeTranslation(3168, 280f, false), 0f)
    }
}
