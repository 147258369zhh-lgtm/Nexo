package io.github.mangi.nexo.agent.tool

import android.view.Display
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLifecycle
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayInterventionReason
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPresentToUserHandlerTest {
    @Test
    fun successfulVirtualHandoffReleasesHostLeaseAndReturnsSourceMetadata() {
        val host = FakeHost(
            snapshot = VirtualDisplaySnapshot(active = true, displayId = 7, sessionId = "session-7", appName = "Demo", packageName = "demo.app"),
            activeDisplayId = 7,
            handoffResult = true,
        )
        val result = JSONObject(AgentPresentToUserHandler(host).execute(JSONObject("""{"reason":"  show user "}""")))
        assertTrue(result.getBoolean("ok"))
        assertEquals("main", result.getString("canvas"))
        assertEquals(Display.DEFAULT_DISPLAY, result.getInt("display_id"))
        assertEquals("session-7", result.getString("source_session_id"))
        assertEquals("demo.app", result.getString("package_name"))
        assertEquals("show user", result.getString("reason"))
        assertEquals(1, host.handoffCalls)
        assertEquals(1, host.releaseCalls)
        assertEquals(0, host.observationClearCalls)
    }

    @Test
    fun failedVirtualHandoffClearsObservationButKeepsLeaseAndDisplay() {
        val host = FakeHost(
            snapshot = VirtualDisplaySnapshot(active = true, displayId = 5, sessionId = "s5"),
            activeDisplayId = 5,
            handoffResult = false,
        )
        val result = JSONObject(AgentPresentToUserHandler(host).execute(JSONObject()))
        assertFalse(result.getBoolean("ok"))
        assertEquals("DISPLAY_HANDOFF_FAILED", result.getString("code"))
        assertEquals(1, host.handoffCalls)
        assertEquals(1, host.observationClearCalls)
        assertEquals(0, host.releaseCalls)
    }

    @Test
    fun mainDisplayPresentationDoesNotCallPlatformHandoff() {
        val host = FakeHost(snapshot = VirtualDisplaySnapshot.Inactive, activeDisplayId = Display.DEFAULT_DISPLAY)
        val result = JSONObject(AgentPresentToUserHandler(host).execute(JSONObject()))
        assertTrue(result.getBoolean("ok"))
        assertTrue(result.getBoolean("presented"))
        assertEquals(0, host.handoffCalls)
        assertEquals(1, host.releaseCalls)
    }

    @Test
    fun rejectedOrMissingLeaseDoesNotClaimInterventionOrReleaseTheDisplay() {
        val active = VirtualDisplaySnapshot(
            active = true, displayId = 7, sessionId = "s7", ownerRunId = "r",
            lifecycle = VirtualDisplayLifecycle.ACTIVE, ownershipGeneration = 4,
        )
        for (snapshot in listOf(active, active.copy(ownerRunId = ""))) {
            val host = FakeHost(snapshot, 7)
            val result = JSONObject(AgentPresentToUserHandler(host).execute(JSONObject().put("intervention_only", true)))
            assertFalse(result.getBoolean("ok"))
            assertEquals("DISPLAY_HANDOFF_FAILED", result.getString("code"))
            assertFalse(result.has("state"))
            assertEquals(snapshot.lease, host.requestedLease)
            assertEquals(1, host.observationClearCalls)
            assertEquals(0, host.handoffCalls)
            assertEquals(0, host.releaseCalls)
        }
    }

    private class FakeHost(
        private val snapshot: VirtualDisplaySnapshot,
        private val activeDisplayId: Int,
        private val handoffResult: Boolean = true,
    ) : AgentPresentToUserHandler.Host {
        var requestedLease: VirtualDisplayLease? = null
        override fun requestVirtualDisplayIntervention(
            lease: VirtualDisplayLease,
            reason: VirtualDisplayInterventionReason,
            prompt: String,
            handoffToMainSuggested: Boolean,
        ): Boolean {
            requestedLease = lease
            return false
        }

        var handoffCalls = 0
        var observationClearCalls = 0
        var releaseCalls = 0
        override fun selectRequestedSessionError(args: JSONObject): String? = null
        override fun currentDisplaySnapshot() = snapshot
        override fun activeDisplayId() = activeDisplayId
        override fun handoffToMainDisplay(): Boolean { handoffCalls++; return handoffResult }
        override fun clearPublishedObservation() { observationClearCalls++ }
        override fun selectMainDisplayAndReleaseLease() { releaseCalls++ }
        override fun addDisplaySessions(result: JSONObject) = result
    }
}
