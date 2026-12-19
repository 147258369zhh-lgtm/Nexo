package io.github.mangi.nexo.agent.tool

import android.view.Display
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayBackend
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLifecycle
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentScreenObservationPolicyTest {
    @Test
    fun mainDisplayObservationDoesNotCarryVirtualLease() {
        assertTrue(AgentScreenObservationPolicy.isPublishedObservationOnCurrentDisplay(
            publishedLease = null,
            activeDisplayId = Display.DEFAULT_DISPLAY,
            activeLease = null,
            virtualDisplayEnabled = { error("main display must not query virtual settings") },
            currentSnapshot = { error("main display must not query a virtual snapshot") },
            publishedManualInputGeneration = -1,
            publishedWidth = null,
            publishedHeight = null,
        ))
        assertFalse(AgentScreenObservationPolicy.isPublishedObservationOnCurrentDisplay(
            publishedLease = null,
            activeDisplayId = 4,
            activeLease = null,
            virtualDisplayEnabled = { error("no lease") },
            currentSnapshot = { error("no lease") },
            publishedManualInputGeneration = -1,
            publishedWidth = null,
            publishedHeight = null,
        ))
    }

    @Test
    fun virtualObservationRequiresSameLeasePolicyEpochAndDimensions() {
        val lease = VirtualDisplayLease("run", "session", 7, ownershipGeneration = 2)
        val snapshot = VirtualDisplaySnapshot(
            active = true,
            displayId = 7,
            sessionId = "session",
            ownerRunId = "run",
            ownershipGeneration = 2,
            lifecycle = VirtualDisplayLifecycle.ACTIVE,
            backend = VirtualDisplayBackend.IN_PROCESS,
            width = 1080,
            height = 2400,
            lastFrameAtElapsedMs = 20,
            manualInputGeneration = 3,
        )
        fun current(
            activeDisplayId: Int = 7,
            activeLease: VirtualDisplayLease? = lease,
            enabled: Boolean = true,
            currentSnapshot: VirtualDisplaySnapshot? = snapshot,
            inputGeneration: Long = 3,
            width: Int? = 1080,
            height: Int? = 2400,
        ) = AgentScreenObservationPolicy.isPublishedObservationOnCurrentDisplay(
            publishedLease = lease,
            activeDisplayId = activeDisplayId,
            activeLease = activeLease,
            virtualDisplayEnabled = { enabled },
            currentSnapshot = { currentSnapshot },
            publishedManualInputGeneration = inputGeneration,
            publishedWidth = width,
            publishedHeight = height,
        )

        assertTrue(current())
        assertFalse(current(activeDisplayId = 8))
        assertFalse(current(activeLease = lease.copy(ownershipGeneration = 1)))
        assertFalse(current(enabled = false))
        assertFalse(current(currentSnapshot = null))
        assertFalse(current(currentSnapshot = snapshot.copy(userControlling = true)))
        assertFalse(current(inputGeneration = 2))
        assertFalse(current(width = 720))
        assertFalse(current(height = 1280))
    }
}
