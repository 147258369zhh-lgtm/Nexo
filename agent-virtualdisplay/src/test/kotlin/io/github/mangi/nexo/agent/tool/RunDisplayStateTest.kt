package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.virtualdisplay.RunDisplaySessions
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RunDisplayStateTest {
    private val initial = VirtualDisplayLease("run", "one", 4)
    private var selected = initial
    private val releases = mutableListOf<VirtualDisplayLease>()
    private val updates = mutableListOf<VirtualDisplayLease?>()
    private var clears = 0
    private val sessions = object : RunDisplaySessions {
        override fun snapshotFor(lease: VirtualDisplayLease?) = null
        override fun refreshLaunchObservation(lease: VirtualDisplayLease?) = null
        override fun snapshotForRun(runId: String) = null
        override fun snapshotsForRun(ownerRunId: String) = emptyList<VirtualDisplaySnapshot>()
        override fun chooseSession(ownerRunId: String, sessionId: String) =
            selected.takeIf { it.ownerRunId == ownerRunId && it.sessionId == sessionId }
        override fun currentLease(ownerRunId: String) = selected.takeIf { it.ownerRunId == ownerRunId }
        override fun validate(lease: VirtualDisplayLease?) = lease == selected
        override fun releaseLease(lease: VirtualDisplayLease?): Boolean {
            if (lease != null) releases.add(lease)
            return validate(lease)
        }
    }
    private val state = RunDisplayState(
        "run", sessions, { true }, { clears++ }, { updates.add(it) }, {}, { error("lost") },
    )

    private fun select() {
        assertNull(state.selectRequestedSession(JSONObject().put("session_id", "one")))
    }

    @Test fun recoveryFollowsReplacementIdAndInvalidatesOldGesture() {
        select()
        val gesture = state.displayLeaseForAction(4)
        selected = initial.copy(displayId = 8, ownershipGeneration = 1)
        assertEquals(8, state.currentActiveDisplayId())
        assertEquals(selected, updates.last())
        assertEquals(2, clears)
        assertEquals(initial, gesture)
        assertFalse(state.isCurrentLease(initial))
        assertNull(state.displayLeaseForAction(4))
    }

    @Test fun ownershipTransferCannotFallBackToMainDisplay() {
        select()
        selected = initial.copy(ownerRunId = "other")
        assertEquals("lost", runCatching { state.currentActiveDisplayId() }.exceptionOrNull()?.message)
        assertNull(state.activeDisplayLease)
        assertNull(updates.last())
        assertEquals(4, state.activeDisplayId)
        assertEquals("DISPLAY_LEASE_EXPIRED", JSONObject(state.selectRequestedSession(
            JSONObject().put("session_id", "one"),
        )!!).getString("code"))
    }

    @Test fun lateReleaseOnlyTargetsLeasesThatWereActuallyHeld() {
        select()
        selected = initial.copy(ownershipGeneration = 2)
        state.releaseLeases()
        assertEquals(setOf(initial), releases.toSet())
        assertEquals(listOf(initial), updates)
        assertNull(state.activeDisplayLease)
    }

    @Test fun releaseGuiUnbindsDeviceButKeepsDestinationPinned() {
        select()
        state.releaseGui()
        assertNull(updates.last())
        assertNull(state.activeDisplayLease)
        assertEquals(4, state.activeDisplayId)
        state.selectMainDisplay()
        assertEquals(0, state.activeDisplayId)
    }

    @Test fun releaseLeasesReleasesEachHeldLeaseOnceAndIsIdempotent() {
        select()
        selected = VirtualDisplayLease("run", "two", 8)
        assertNull(state.selectRequestedSession(JSONObject().put("session_id", "two")))
        state.releaseLeases()
        state.releaseLeases()
        assertEquals(listOf(initial, selected).toSet(), releases.toSet())
        assertEquals(2, releases.size)
    }
}
