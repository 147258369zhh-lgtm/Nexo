package io.github.mangi.nexo.agent.virtualdisplay

import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy.CanvasTarget
import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy.RequestedDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualDisplayLaunchPolicyTest {
    @Test fun allDisplayProfilesDestroyRemainingContentOnRemoval() {
        assertTrue(CanvasRoutingPolicy.FLAG_CANDIDATES.isNotEmpty())
        CanvasRoutingPolicy.FLAG_CANDIDATES.forEach { flags ->
            assertTrue(CanvasRoutingPolicy.destroysContentOnRemoval(flags))
            assertFalse(CanvasRoutingPolicy.destroysContentOnRemoval(flags and CanvasRoutingPolicy.FLAG_DESTROY_CONTENT_ON_REMOVAL.inv()))
        }
    }

    @Test fun rootDisplayReadyRejectsFlagsThatCanMoveContentOnRemoval() {
        val flags = CanvasRoutingPolicy.CAPTURE_COMPAT_FLAGS
        assertEquals(VirtualDisplayCommandMain.DisplayReady(7, flags),
            VirtualDisplayCommandMain.parseDisplayReadyLine("NEXO_VD_READY:7:$flags"))
        val unsafeFlags = flags and CanvasRoutingPolicy.FLAG_DESTROY_CONTENT_ON_REMOVAL.inv()
        assertNull(VirtualDisplayCommandMain.parseDisplayReadyLine("NEXO_VD_READY:7:$unsafeFlags"))
    }

    private fun plan(
        requested: RequestedDisplay = RequestedDisplay.AUTO,
        enabled: Boolean = true,
        backend: Boolean = true,
        keepVirtual: Boolean = false,
        foreground: String? = null,
    ) = CanvasRoutingPolicy.planLaunch(enabled, backend, requested, keepVirtual, "app.target", foreground, "app.nexo")

    @Test fun explicitlyVirtualNeverFallsBackToMain() {
        assertEquals("VIRTUAL_DISPLAY_DISABLED", plan(RequestedDisplay.VIRTUAL, enabled = false).failure)
        assertEquals("VIRTUAL_DISPLAY_BACKEND_UNAVAILABLE", plan(RequestedDisplay.VIRTUAL, backend = false).failure)
        assertEquals("VIRTUAL_APP_CONFLICT", plan(RequestedDisplay.VIRTUAL, foreground = "app.target").failure)
    }

    @Test fun establishedRouteStaysVirtualButExplicitMainStillWorks() {
        assertEquals("VIRTUAL_DISPLAY_BACKEND_UNAVAILABLE", plan(backend = false, keepVirtual = true).failure)
        assertEquals("VIRTUAL_APP_CONFLICT", plan(keepVirtual = true, foreground = "app.target").failure)
        assertEquals(CanvasTarget.VIRTUAL_DISPLAY, plan(keepVirtual = true).target)
        assertEquals(CanvasTarget.MAIN_DISPLAY, plan(RequestedDisplay.MAIN, backend = false, keepVirtual = true).target)
        assertEquals(CanvasTarget.MAIN_DISPLAY, plan(backend = false).target)
    }

    @Test fun firstFrameTargetWindowAndInputAreDistinct() {
        val starting = VirtualDisplaySnapshot(active = true, lifecycle = VirtualDisplayLifecycle.ACTIVE,
            displayId = 7, ownerRunId = "run", sessionId = "screen", awaitingTargetWindow = true)
        assertEquals(VirtualDisplayReadiness.WAITING_FOR_FRAME, starting.readiness)
        val pictured = starting.copy(lastFrameAtElapsedMs = 1)
        assertEquals(VirtualDisplayReadiness.WAITING_FOR_WINDOW, pictured.readiness)
        assertFalse(pictured.canTryInput)
        val ready = pictured.copy(awaitingTargetWindow = false)
        assertTrue(ready.canTryInput)
        assertEquals(VirtualDisplayReadiness.VIEW_ONLY, ready.copy(flagProfile = VirtualDisplayFlagProfile.CAPTURE_COMPAT).readiness)
        assertEquals(VirtualDisplayReadiness.SURFACE_PAUSED, ready.copy(surfacePaused = true).readiness)
        assertEquals(VirtualDisplayReadiness.UNAVAILABLE, ready.copy(failureReason = "LAUNCH_UNCONFIRMED").readiness)
    }

    @Test fun actualDisplayAspectIsPreservedInBothOrientations() {
        assertEquals(0.45f, VirtualDisplaySnapshot(width = 1080, height = 2400).aspectRatio, 0.001f)
        assertEquals(2.222f, VirtualDisplaySnapshot(width = 2400, height = 1080).aspectRatio, 0.001f)
        assertTrue(VirtualDisplaySnapshot(width = 0, height = 0).aspectRatio in 0f..1f)
    }

    @org.junit.Test fun detectsShellLaunchRejectionDespiteZeroExitStatus() {
        org.junit.Assert.assertTrue(hasVirtualActivityLaunchError("Starting: Intent {}\nError type 3", ""))
        org.junit.Assert.assertTrue(hasVirtualActivityLaunchError("Starting: Intent {}", "SecurityException: display denied"))
        org.junit.Assert.assertFalse(hasVirtualActivityLaunchError("Starting: Intent {}\nStatus: ok", ""))
        // Task reuse is a different outcome; the target display/window probe remains authoritative.
        org.junit.Assert.assertFalse(hasVirtualActivityLaunchError("Warning: Activity not started, task brought to front", ""))
    }
}
