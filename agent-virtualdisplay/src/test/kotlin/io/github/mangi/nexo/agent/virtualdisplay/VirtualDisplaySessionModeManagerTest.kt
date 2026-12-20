package io.github.mangi.nexo.agent.virtualdisplay

import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayInterventionReason
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualDisplaySessionModeManagerTest {
    @Test fun interventionPausesOnceAndResumesAfterResolution() {
        val snapshots = MutableStateFlow(VirtualDisplaySnapshot(
            active = true, lifecycle = VirtualDisplayLifecycle.ACTIVE,
            sessionId = "session", ownerRunId = "run", displayId = 4,
        ))
        val paused = mutableListOf<String>()
        val resumed = mutableListOf<String>()
        val manager = VirtualDisplaySessionModeManager(
            ReentrantLock(), snapshots, AtomicLong(), { _, _ -> true },
            { paused.add(it); true }, { resumed.add(it) },
        )
        assertTrue(manager.requestIntervention(VirtualDisplayInterventionReason.CAPTCHA))
        assertTrue(manager.requestIntervention(VirtualDisplayInterventionReason.CAPTCHA))
        assertTrue(snapshots.value.needsIntervention)
        assertTrue(manager.expandForUser())
        assertTrue(manager.expandForUser())
        assertEquals(listOf("run"), paused)
        assertTrue(manager.resolveIntervention())
        assertFalse(snapshots.value.needsIntervention)
        assertEquals(listOf("run"), resumed)
    }

    @Test fun leaseReplacedWhilePausingUndoesPauseEvenForSameRun() {
        val snapshots = MutableStateFlow(VirtualDisplaySnapshot(
            active = true, lifecycle = VirtualDisplayLifecycle.ACTIVE,
            sessionId = "session", ownerRunId = "run", displayId = 4,
        ))
        val resumed = mutableListOf<String>()
        val manager = VirtualDisplaySessionModeManager(
            ReentrantLock(), snapshots, AtomicLong(), { _, _ -> true },
            { snapshots.value = snapshots.value.copy(ownershipGeneration = 7L); true },
            { resumed.add(it) },
        )
        assertTrue(manager.expandForUser())
        assertEquals(listOf("run"), resumed)
    }
}
