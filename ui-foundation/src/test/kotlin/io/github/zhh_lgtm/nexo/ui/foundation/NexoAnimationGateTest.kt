package io.github.zhh_lgtm.nexo.ui.foundation

import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.Lifecycle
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
    fun coveredEntryPausesUntilItTransitionsOrResumes() {
        assertFalse(pageMotionActive(Lifecycle.State.STARTED, transitioning = false))
        assertTrue(pageMotionActive(Lifecycle.State.STARTED, transitioning = true))
        assertTrue(pageMotionActive(Lifecycle.State.RESUMED, transitioning = false))
        assertTrue(pageMotionActive(Lifecycle.State.RESUMED, transitioning = true))
        assertFalse(pageMotionActive(Lifecycle.State.CREATED, transitioning = true))
        assertFalse(pageMotionActive(Lifecycle.State.DESTROYED, transitioning = true))
    }

    @Test
    fun coveredPageAndItsBlockersDoNotFreezeTheTopPage() {
        val host = MotionGate()
        val active = mutableStateOf(true)
        val first = MotionGate(host, active)
        val second = MotionGate(host, mutableStateOf(true))
        val dialog = Any()
        val scroll = Any()
        assertFalse(first.blocked)
        active.value = false
        assertTrue(first.blocked)
        assertFalse(second.blocked)
        first.blockers[dialog] = true
        active.value = true
        assertTrue(first.blocked)
        assertFalse(second.blocked)
        host.blockers[scroll] = true
        first.blockers.remove(dialog)
        assertTrue(first.blocked)
        assertTrue(second.blocked)
        host.blockers.remove(scroll)
        assertFalse(first.blocked)
        assertFalse(second.blocked)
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
