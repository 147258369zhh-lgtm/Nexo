package io.github.mangi.nexo.agent.virtualdisplay

import android.app.Application
import io.github.mangi.nexo.agent.overlay.OverlayHost
import io.github.mangi.nexo.agent.overlay.OverlaySurface
import io.github.mangi.nexo.agent.tool.AgentPresentToUserHandler
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayInterventionReason
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayMode
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayState
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class VirtualDisplayDualModeTest {
    @org.junit.Before
    fun bindDisplayHost() {
        VirtualDisplayController.bind(AppVirtualDisplayHost)
    }


    @Suppress("UNCHECKED_CAST")
    private fun primarySnapshots(): MutableStateFlow<VirtualDisplaySnapshot> =
        VirtualDisplaySessionController::class.java
            .getDeclaredField("mutableSnapshots")
            .apply { isAccessible = true }
            .get(VirtualDisplayController.primaryForTest) as MutableStateFlow<VirtualDisplaySnapshot>

    private fun activeSession(ownerRunId: String = "dual-run") = VirtualDisplaySnapshot(
        active = true,
        displayId = 9,
        width = 1080,
        height = 2400,
        appName = "Shop",
        packageName = "com.example.shop",
        sessionId = "dual-session-9",
        ownerRunId = ownerRunId,
        lifecycle = VirtualDisplayLifecycle.ACTIVE,
        startedAtElapsedMs = 1L,
        lastFrameAtElapsedMs = 10L,
    )

    @Test
    fun `Mode A enforces strictly voice-free bar and Mode B one-tap return restores Mode A`() {
        val host = OverlayHost(isAppForeground = { false })
        assertFalse(OverlaySurface.VIRTUAL_DISPLAY_BAR.supportsVoice)
        assertFalse(host.hasVoiceControls(OverlaySurface.VIRTUAL_DISPLAY_BAR))
        assertFalse(OverlaySurface.RUNNING_CAPSULE.supportsVoice)

        val snapshots = primarySnapshots()
        val previous = snapshots.value
        try {
            snapshots.value = activeSession("dual-run")
            val lease = VirtualDisplayController.claimLease("dual-run")!!

            // Mode A default: RunningBackground, zero voice.
            assertEquals(VirtualDisplayMode.BACKGROUND_SILENT, snapshots.value.effectiveMode)
            assertFalse(snapshots.value.supportsVoice)
            assertFalse(snapshots.value.expandedForUser)
            assertFalse(snapshots.value.userControlling)

            // Mode B: expand for user with manual takeover.
            assertTrue(VirtualDisplayController.expandForUser(manualTakeover = true, lease = lease))
            assertTrue(snapshots.value.expandedForUser)
            assertTrue(snapshots.value.userControlling)
            assertTrue(snapshots.value.machineState is VirtualDisplayState.ExpandedForUser)
            assertEquals(VirtualDisplayMode.EXPANDED_INTERACTIVE, snapshots.value.effectiveMode)

            // One-tap return to background restores Mode A and clears userControlling.
            assertTrue(VirtualDisplayController.returnToBackground(stepSummary = "交还后台继续", lease = lease))
            assertFalse(snapshots.value.expandedForUser)
            assertFalse(snapshots.value.userControlling)
            assertTrue(snapshots.value.machineState is VirtualDisplayState.RunningBackground)
            assertEquals(VirtualDisplayMode.BACKGROUND_SILENT, snapshots.value.effectiveMode)
            assertEquals("交还后台继续", snapshots.value.stepSummary)
        } finally {
            snapshots.value = previous
        }
    }

    @Test
    fun `AgentPresentToUserHandler transitions active VD session cleanly into NeedsIntervention and back`() {
        val snapshots = primarySnapshots()
        val previous = snapshots.value
        try {
            snapshots.value = activeSession("intervention-run")
            val lease = VirtualDisplayController.claimLease("intervention-run")!!

            var handoffCount = 0
            val host = object : AgentPresentToUserHandler.Host {
                override fun selectRequestedSessionError(args: JSONObject): String? = null
                override fun currentDisplaySnapshot(): VirtualDisplaySnapshot = snapshots.value
                override fun activeDisplayId(): Int = snapshots.value.displayId
                override fun handoffToMainDisplay(): Boolean {
                    handoffCount++
                    return true
                }
                override fun clearPublishedObservation() {}
                override fun selectMainDisplayAndReleaseLease() {}
                override fun addDisplaySessions(result: JSONObject): JSONObject = result
            }

            // Intervention-only mode stays on virtual display in NeedsIntervention state.
            val response = JSONObject(
                AgentPresentToUserHandler(host).execute(
                    JSONObject()
                        .put("reason", "请完成滑块验证后继续")
                        .put("stay_in_virtual_display", true),
                ),
            )
            assertTrue(response.getBoolean("ok"))
            assertEquals("NeedsIntervention", response.getString("state"))
            assertEquals("captcha", response.getString("intervention_reason"))
            assertEquals(0, handoffCount)

            assertTrue(snapshots.value.needsIntervention)
            assertEquals(VirtualDisplayInterventionReason.CAPTCHA, snapshots.value.interventionReason)
            assertEquals(VirtualDisplayMode.NEEDS_INTERVENTION, snapshots.value.effectiveMode)
            assertTrue(snapshots.value.machineState is VirtualDisplayState.NeedsIntervention)

            // User resolves intervention -> returns cleanly to Mode A silent background.
            assertTrue(VirtualDisplayController.resolveIntervention(returnToBackground = true, lease = lease))
            assertFalse(snapshots.value.needsIntervention)
            assertNull(snapshots.value.interventionReason)
            assertTrue(snapshots.value.machineState is VirtualDisplayState.RunningBackground)
        } finally {
            snapshots.value = previous
        }
    }

    @Test
    fun `NeedsIntervention blocks agent input and expandForUser pauses guiControl while preserving intervention context`() {
        var pausedRuns = mutableListOf<String>()
        var resumedRuns = mutableListOf<String>()
        val controller = VirtualDisplaySessionController(
            onPauseGuiControl = { runId -> pausedRuns += runId; true },
            onResumeGuiControl = { runId -> resumedRuns += runId },
        )
        @Suppress("UNCHECKED_CAST")
        val snapshots = VirtualDisplaySessionController::class.java
            .getDeclaredField("mutableSnapshots")
            .apply { isAccessible = true }
            .get(controller) as MutableStateFlow<VirtualDisplaySnapshot>
        try {
            snapshots.value = activeSession("guard-run")
            val lease = controller.claimLease("guard-run")!!
            assertTrue(controller.dispatchIfLeaseCurrent(lease) {})

            // Enter NeedsIntervention -> Agent input MUST be blocked!
            assertTrue(
                controller.requestIntervention(
                    reason = VirtualDisplayInterventionReason.PAYMENT,
                    prompt = "请人工确认支付密码",
                    lease = lease,
                    ownerRunId = "guard-run",
                ),
            )
            assertFalse(controller.canDispatchAgentInput(lease))
            assertFalse(controller.dispatchIfLeaseCurrent(lease) { error("Agent input must be rejected during NeedsIntervention") })
            assertEquals("DISPLAY_NEEDS_INTERVENTION", controller.leaseRejectionCode(lease))

            // Expanding for user from NeedsIntervention MUST pause guiControl AND preserve intervention context!
            assertTrue(controller.expandForUser(manualTakeover = false, lease = lease))
            assertEquals(listOf("guard-run"), pausedRuns)
            assertTrue(snapshots.value.expandedForUser)
            assertTrue(snapshots.value.userControlling)
            assertEquals(VirtualDisplayInterventionReason.PAYMENT, snapshots.value.interventionReason)
            assertEquals("请人工确认支付密码", snapshots.value.interventionPrompt)
            assertTrue(snapshots.value.needsIntervention)
            assertFalse(controller.dispatchIfLeaseCurrent(lease) { error("Agent input must remain blocked while expanded during intervention") })

            // Resolving intervention clears intervention context, resumes guiControl, and unblocks Agent input!
            assertTrue(controller.resolveIntervention(returnToBackground = true, lease = lease))
            assertEquals(listOf("guard-run"), resumedRuns)
            assertNull(snapshots.value.interventionReason)
            assertEquals("", snapshots.value.interventionPrompt)
            assertFalse(snapshots.value.needsIntervention)
            assertFalse(snapshots.value.expandedForUser)
            assertFalse(snapshots.value.userControlling)
            assertTrue(controller.dispatchIfLeaseCurrent(lease) {})
        } finally {
            snapshots.value = VirtualDisplaySnapshot.Inactive
            controller.shutdownExecutors()
        }
    }
}
