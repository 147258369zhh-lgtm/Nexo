package io.github.zhh_lgtm.nexo.ui.foundation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NexoAnimationGateTest {
    @Test
    fun animationsRunOnlyWhileForegroundAndSystemAnimationsAreEnabled() {
        assertTrue(foregroundAnimationActive(resumed = true, animatorEnabled = true))
        assertFalse(foregroundAnimationActive(resumed = false, animatorEnabled = true))
        assertFalse(foregroundAnimationActive(resumed = true, animatorEnabled = false))
        assertFalse(foregroundAnimationActive(resumed = false, animatorEnabled = false))
    }
    @Test
    fun independentBlockersRemainActiveUntilEachIsRemoved() {
        val gate = MotionGate()
        val first = Any()
        val second = Any()
        assertFalse(gate.blocked)
        gate.blockers[first] = true
        gate.blockers[second] = true
        gate.blockers.remove(first)
        assertTrue(gate.blocked)
        gate.blockers.remove(second)
        assertFalse(gate.blocked)
    }
}
