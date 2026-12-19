package io.github.mangi.nexo.agent.overlay

import org.junit.Assert.assertEquals
import org.junit.Test

class OverlayHostOwnershipTest {
    @Test fun removedOwnerNoLongerReceivesSuppressionChanges() {
        val host = OverlayHost { false }
        val events = mutableListOf<Boolean>()
        val capsule = OverlaySurface.RUNNING_CAPSULE
        host.register(capsule, "old", onSuppressedChanged = { events.add(it) })
        host.setActive(OverlaySurface.VOICE_ASSISTANT_PANEL, true)
        host.unregister(capsule, "old")
        host.setActive(OverlaySurface.VOICE_ASSISTANT_PANEL, false)
        assertEquals(listOf(true), events)
    }
}
