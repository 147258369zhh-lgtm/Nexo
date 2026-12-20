package io.github.mangi.nexo.agent.tool

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLaunchResult
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentOpenUriHandlerTest {
    private val context get() = RuntimeEnvironment.getApplication() as Context

    @Test
    fun invalidUriAndUnresolvedUriFailBeforePlanningOrLaunching() {
        val host = FakeHost(context)
        assertEquals("INVALID_ARGUMENT", result(host, "{}").getString("code"))
        assertEquals("INVALID_ARGUMENT", result(host, """{"uri":"relative/path"}""").getString("code"))
        assertEquals(0, host.contextLookups)
        host.resolves = false
        assertEquals("NO_ACTIVITY", result(host, """{"uri":"https://example.com"}""").getString("code"))
        assertEquals(1, host.contextLookups)
        assertEquals(0, host.planCalls)
        assertEquals(0, host.mainLaunchCalls)
        assertEquals(0, host.virtualLaunchCalls)
    }

    @Test
    fun mainDisplayLaunchClearsLeaseAndKeepsHttpsUriInResult() {
        val host = FakeHost(context, target = CanvasRoutingPolicy.CanvasTarget.MAIN_DISPLAY)
        val response = result(host, """{"uri":"https://example.com/path"}""")
        assertTrue(response.getBoolean("ok"))
        assertEquals("https", response.getString("scheme"))
        assertEquals("https://example.com/path", response.getString("display_uri"))
        assertEquals("main", response.getString("canvas"))
        assertEquals(1, host.mainLaunchCalls)
        assertEquals(0, host.virtualLaunchCalls)
        assertEquals(1, host.addSessionsCalls)
        assertEquals(1, host.contextLookups)
    }

    @Test
    fun virtualLaunchSuccessPinsTheAcceptedDisplayAndReturnsReadiness() {
        val snapshot = VirtualDisplaySnapshot(
            active = true,
            displayId = 8,
            sessionId = "uri-session",
            ownerRunId = "run",
            lifecycle = io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLifecycle.ACTIVE,
            lastFrameAtElapsedMs = 1,
        )
        val host = FakeHost(context, target = CanvasRoutingPolicy.CanvasTarget.VIRTUAL_DISPLAY, launchResult = VirtualDisplayLaunchResult(8, snapshot))
        val response = result(host, """{"uri":"custom://host/path"}""")
        assertTrue(response.getBoolean("ok"))
        assertEquals("virtual", response.getString("canvas"))
        assertEquals(8, response.getInt("display_id"))
        assertEquals("ready", response.getString("readiness"))
        assertEquals(1, host.virtualLaunchCalls)
        assertEquals(1, host.finishCalls)
        assertEquals(1, host.contextLookups)
        assertEquals(0, host.mainLaunchCalls)
    }

    @Test
    fun virtualLaunchFailureNeverFallsBackToMainDisplay() {
        val failure = VirtualDisplaySnapshot(failureReason = "LAUNCH_UNCONFIRMED")
        val host = FakeHost(context, target = CanvasRoutingPolicy.CanvasTarget.VIRTUAL_DISPLAY, launchResult = VirtualDisplayLaunchResult(snapshot = failure))
        val response = result(host, """{"uri":"custom://host/path"}""")
        assertFalse(response.getBoolean("ok"))
        assertEquals("LAUNCH_UNCONFIRMED", response.getString("code"))
        assertEquals(1, host.virtualLaunchCalls)
        assertEquals(1, host.finishCalls)
        assertEquals(0, host.mainLaunchCalls)
    }

    @Test
    fun sessionConflictsAndCapacityFailuresStopBeforeActivityLaunch() {
        val conflictHost = FakeHost(context)
        assertEquals("INVALID_ARGUMENT", result(conflictHost, """{"uri":"https://example.com","new_session":true,"session_id":"s1"}""").getString("code"))
        assertEquals(0, conflictHost.selectSessionCalls)
        val limitedHost = FakeHost(context, sessionAvailable = false)
        assertEquals("DISPLAY_SESSION_LIMIT", result(limitedHost, """{"uri":"https://example.com","new_session":true}""").getString("code"))
        assertEquals(0, limitedHost.mainLaunchCalls)
        assertEquals(0, limitedHost.virtualLaunchCalls)
    }

    private fun result(host: FakeHost, args: String): JSONObject =
        JSONObject(AgentOpenUriHandler(host).execute(JSONObject(args)))

    private class FakeHost(
        context: Context,
        private val target: CanvasRoutingPolicy.CanvasTarget = CanvasRoutingPolicy.CanvasTarget.MAIN_DISPLAY,
        private val sessionAvailable: Boolean = true,
        private val launchResult: VirtualDisplayLaunchResult = VirtualDisplayLaunchResult(8, VirtualDisplaySnapshot(active = true, displayId = 8, sessionId = "s")),
    ) : AgentOpenUriHandler.Host {
        var resolves = true
        var planCalls = 0
        var mainLaunchCalls = 0
        var virtualLaunchCalls = 0
        var finishCalls = 0
        var addSessionsCalls = 0
        var selectSessionCalls = 0
        var contextLookups = 0
        private val launchContext = ContextWrapper(context)
        override fun requireLaunchContext(): Context { contextLookups++; return launchContext }
        override fun selectRequestedSessionError(args: JSONObject): String? { selectSessionCalls++; return null }
        override fun additionalSessionAvailable() = sessionAvailable
        override fun canResolveActivity(context: Context, intent: Intent): Boolean {
            assertSame(launchContext, context)
            return resolves
        }
        override fun resolvedPackage(context: Context, intent: Intent): String {
            assertSame(launchContext, context)
            return "browser.app"
        }
        override fun planDisplayLaunch(requested: CanvasRoutingPolicy.RequestedDisplay, targetPackage: String?, virtualSessionRequested: Boolean): CanvasRoutingPolicy.LaunchPlan {
            planCalls++
            return CanvasRoutingPolicy.LaunchPlan(target = target)
        }
        override fun hasActiveVirtualDisplay() = true
        override fun reacquireActiveDisplayLease(): VirtualDisplayLease? = VirtualDisplayLease("run", "old", 7)
        override fun launchOnVirtualDisplay(context: Context, intent: Intent, targetLabel: String, lease: VirtualDisplayLease?, newSession: Boolean): VirtualDisplayLaunchResult {
            assertSame(launchContext, context)
            virtualLaunchCalls++
            return launchResult
        }
        override fun finishVirtualLaunch(result: VirtualDisplayLaunchResult, previous: VirtualDisplayLease?): VirtualDisplaySnapshot? {
            finishCalls++
            return result.snapshot?.takeIf { result.acceptedDisplayId == it.displayId }
        }
        override fun virtualLaunchError(code: String, snapshot: VirtualDisplaySnapshot?): String =
            AgentVirtualDisplayResultContract.failure(code, snapshot)
        override fun startOnMainDisplay(context: Context, intent: Intent): Int {
            assertSame(launchContext, context)
            mainLaunchCalls++
            return android.view.Display.DEFAULT_DISPLAY
        }
        override fun addDisplaySessions(result: JSONObject): JSONObject { addSessionsCalls++; return result }
        override fun logUriStarted(canvas: String, displayId: Int) = Unit
    }
}
