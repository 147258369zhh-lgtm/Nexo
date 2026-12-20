package io.github.mangi.nexo.agent.virtualdisplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualDisplayChannelStatusTest {
    @Test fun projectionIsOwnerBoundAndContainsOnlyOperationalFlags() {
        val snapshot = VirtualDisplaySnapshot(
            active = true,
            ownerRunId = "owner",
            lifecycle = VirtualDisplayLifecycle.ACTIVE,
            lastFrameAtElapsedMs = 1,
            packageName = "private.package",
            stepSummary = "private text",
        )
        val owned = VirtualDisplayChannelStatus.project(snapshot, "owner")
        assertEquals(setOf("ready", "needs_intervention", "can_input"), owned.keys().asSequence().toSet())
        assertTrue(owned.getBoolean("ready"))
        assertTrue(owned.getBoolean("can_input"))
        val other = VirtualDisplayChannelStatus.project(snapshot, "other")
        assertFalse(other.getBoolean("ready"))
        assertFalse(other.getBoolean("can_input"))
        assertFalse(VirtualDisplayChannelStatus.project(snapshot, null).getBoolean("ready"))
        assertFalse(owned.toString().contains("private"))
        val preview = snapshot.copy(ownerRunId = "", previewOwnerRunId = "owner")
        assertFalse(VirtualDisplayChannelStatus.project(preview, "owner").getBoolean("ready"))
        val intervention = snapshot.copy(
            interventionReason = io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayInterventionReason.LOGIN,
        )
        val paused = VirtualDisplayChannelStatus.project(intervention, "owner")
        assertTrue(paused.getBoolean("needs_intervention"))
        assertFalse(paused.getBoolean("can_input"))
    }

    @Test fun interventionAndManualControlPreventInput() {
        val snapshot = VirtualDisplaySnapshot(
            active = true,
            ownerRunId = "owner",
            lifecycle = VirtualDisplayLifecycle.ACTIVE,
            lastFrameAtElapsedMs = 1,
            userControlling = true,
        )
        assertFalse(VirtualDisplayChannelStatus.project(snapshot, "owner").getBoolean("can_input"))
    }
}
