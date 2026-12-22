package io.github.mangi.nexo.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class ParticleFrameRateTest {
    @Test fun skipsSimulationAndInvalidationBetweenFrames() {
        for (refreshRate in listOf(60, 120)) {
            for ((seconds, target) in listOf(0f to 60, 2f to 30)) {
                var last = 0L
                var steps = 0
                repeat(refreshRate) {
                    val now = 1L + it * 1_000_000_000L / refreshRate
                    if (particleFrameDue(now, last, seconds)) {
                        last = now
                        steps++
                    }
                }
                assertEquals(target, steps)
            }
        }
    }
}
