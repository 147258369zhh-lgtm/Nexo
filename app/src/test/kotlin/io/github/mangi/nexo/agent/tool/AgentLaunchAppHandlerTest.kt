package io.github.mangi.nexo.agent.tool

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import io.github.mangi.nexo.agent.device.LauncherAppInfo
import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLaunchResult
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLifecycle
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentLaunchAppHandlerTest {
    @Test
    fun invalidRequestAndSessionLimitStopBeforeResolvingOrLaunching() {
        val invalid = FakeHost()
        assertEquals("INVALID_ARGUMENT", execute(invalid, "{}").getString("code"))
        assertEquals(0, invalid.intentCalls)
        assertEquals(0, invalid.contextLookups)
        val limited = FakeHost(sessionAvailable = false)
        assertEquals("DISPLAY_SESSION_LIMIT", execute(limited, """{"app_name":"Demo","new_session":true}""").getString("code"))
        assertEquals(0, limited.intentCalls)
        assertEquals(0, limited.contextLookups)
        assertEquals(0, limited.mainLaunchCalls)
    }

    @Test
    fun conflictingSessionArgumentsAreRejectedWithoutSelectingASession() {
        val host = FakeHost(sessionAvailable = false, selectionError = "DISPLAY_LEASE_EXPIRED")
        val response = execute(host, """{"new_session":true,"session_id":"expired","display":"side"}""")
        assertEquals("INVALID_ARGUMENT", response.getString("code"))
        assertEquals("new_session 与 session_id 不能同时使用", response.getString("message"))
        assertEquals(emptyList<String>(), host.sessionChecks)
    }

    @Test
    fun expiredSessionAndExhaustedCapacityTakePrecedenceOverInvalidLaunchArguments() {
        val expired = FakeHost(selectionError = "DISPLAY_LEASE_EXPIRED")
        assertEquals("DISPLAY_LEASE_EXPIRED", execute(expired, """{"session_id":"expired","display":"side"}""").getString("code"))
        assertEquals(listOf("select"), expired.sessionChecks)
        val full = FakeHost(sessionAvailable = false)
        assertEquals("DISPLAY_SESSION_LIMIT", execute(full, """{"new_session":true}""").getString("code"))
        assertEquals(listOf("select", "capacity"), full.sessionChecks)
        assertEquals(0, expired.intentCalls)
        assertEquals(0, full.intentCalls)
    }

    @Test
    fun missingOrAmbiguousAppsKeepDiagnosticsAndCandidateLimit() {
        val missing = FakeHost(matches = emptyList())
        assertEquals("APP_NOT_FOUND", execute(missing, """{"app_name":"Missing"}""").getString("code"))
        val matches = (1..12).map { LauncherAppInfo("app.$it", "Demo $it") }
        val ambiguous = FakeHost(matches = matches)
        val response = execute(ambiguous, """{"app_name":"Demo"}""")
        assertEquals("AMBIGUOUS_APP", response.getString("code"))
        assertEquals(10, response.getJSONArray("candidates").length())
        assertEquals(0, ambiguous.contextLookups)
    }

    @Test
    fun exactNameMatchWinsAmongOtherCandidates() {
        val host = FakeHost(matches = listOf(LauncherAppInfo("app.demo", "Demo"), LauncherAppInfo("app.demo2", "Demo Plus")))
        val response = execute(host, """{"app_name":"Demo"}""")
        assertTrue(response.getBoolean("ok"))
        assertEquals("app.demo", response.getString("package_name"))
        assertEquals(1, host.mainLaunchCalls)
    }

    @Test
    fun unlaunchableAppReturnsBeforeDisplayPlanning() {
        val host = FakeHost(intentAvailable = false)
        assertEquals("APP_NOT_LAUNCHABLE", execute(host, """{"package_name":"app.target"}""").getString("code"))
        assertEquals(0, host.planCalls)
        assertEquals(0, host.mainLaunchCalls)
    }

    @Test
    fun mainLaunchSetsExpectedFlagsAndHostClearsLease() {
        val host = FakeHost(target = CanvasRoutingPolicy.CanvasTarget.MAIN_DISPLAY)
        val response = execute(host, """{"package_name":"app.target","app_name":"Target"}""")
        assertTrue(response.getBoolean("ok"))
        assertEquals("main", response.getString("canvas"))
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED, host.intent?.flags)
        assertEquals(1, host.contextLookups)
        assertEquals(1, host.mainLaunchCalls)
        assertEquals(0, host.virtualLaunchCalls)
    }

    @Test
    fun virtualLaunchPinsAcceptedDisplayAndFailureNeverFallsBackToMain() {
        val snapshot = VirtualDisplaySnapshot(
            active = true, displayId = 9, sessionId = "s9", ownerRunId = "run",
            lifecycle = VirtualDisplayLifecycle.ACTIVE, lastFrameAtElapsedMs = 1,
        )
        val success = FakeHost(target = CanvasRoutingPolicy.CanvasTarget.VIRTUAL_DISPLAY,
            launchResult = VirtualDisplayLaunchResult(9, snapshot))
        val response = execute(success, """{"package_name":"app.target"}""")
        assertTrue(response.getBoolean("ok"))
        assertEquals(9, response.getInt("display_id"))
        assertEquals("ready", response.getString("readiness"))
        assertEquals(1, success.finishCalls)
        assertEquals(1, success.contextLookups)
        assertEquals(0, success.mainLaunchCalls)

        val failure = FakeHost(target = CanvasRoutingPolicy.CanvasTarget.VIRTUAL_DISPLAY,
            launchResult = VirtualDisplayLaunchResult(snapshot = snapshot.copy(failureReason = "LAUNCH_UNCONFIRMED")))
        val failed = execute(failure, """{"package_name":"app.target"}""")
        assertFalse(failed.getBoolean("ok"))
        assertEquals("LAUNCH_UNCONFIRMED", failed.getString("code"))
        assertEquals(0, failure.mainLaunchCalls)
    }

    private fun execute(host: FakeHost, args: String) = JSONObject(AgentLaunchAppHandler(host).execute(JSONObject(args)))

    private class FakeHost(
        private val matches: List<LauncherAppInfo> = emptyList(),
        private val sessionAvailable: Boolean = true,
        private val selectionError: String? = null,
        private val intentAvailable: Boolean = true,
        private val target: CanvasRoutingPolicy.CanvasTarget = CanvasRoutingPolicy.CanvasTarget.MAIN_DISPLAY,
        private val launchResult: VirtualDisplayLaunchResult = VirtualDisplayLaunchResult(9, VirtualDisplaySnapshot(active = true, displayId = 9, sessionId = "s9")),
    ) : AgentLaunchAppHandler.Host {
        var intentCalls = 0
        var planCalls = 0
        var mainLaunchCalls = 0
        var virtualLaunchCalls = 0
        var finishCalls = 0
        var intent: Intent? = null
        var contextLookups = 0
        private val launchContext = ContextWrapper(RuntimeEnvironment.getApplication())
        override fun requireLaunchContext(): Context { contextLookups++; return launchContext }
        val sessionChecks = mutableListOf<String>()
        override fun selectRequestedSessionError(args: JSONObject): String? {
            sessionChecks.add("select")
            return selectionError?.let { JSONObject().put("ok", false).put("code", it).toString() }
        }
        override fun additionalSessionAvailable(): Boolean {
            sessionChecks.add("capacity")
            return sessionAvailable
        }
        override fun findAppByPackage(packageName: String) = null
        override fun findAppsByName(query: String, includeSystem: Boolean) = matches
        override fun candidatesJson(apps: List<LauncherAppInfo>) = JSONArray().apply {
            apps.forEach { put(JSONObject().put("package_name", it.packageName).put("app_name", it.appName)) }
        }
        override fun launchIntent(context: Context, packageName: String): Intent? {
            assertSame(launchContext, context)
            intentCalls++
            return if (intentAvailable) Intent("test.launch").also { intent = it } else null
        }
        override fun planDisplayLaunch(requested: CanvasRoutingPolicy.RequestedDisplay, targetPackage: String?, virtualSessionRequested: Boolean): CanvasRoutingPolicy.LaunchPlan {
            planCalls++
            return CanvasRoutingPolicy.LaunchPlan(target = target)
        }
        override fun hasActiveVirtualDisplay() = true
        override fun reacquireActiveDisplayLease() = VirtualDisplayLease("run", "old", 7)
        override fun launchOnVirtualDisplay(context: Context, app: LauncherAppInfo, intent: Intent, lease: VirtualDisplayLease?, newSession: Boolean): VirtualDisplayLaunchResult {
            assertSame(launchContext, context)
            virtualLaunchCalls++
            return launchResult
        }
        override fun finishVirtualLaunch(result: VirtualDisplayLaunchResult, previous: VirtualDisplayLease?): VirtualDisplaySnapshot? {
            finishCalls++
            return result.snapshot?.takeIf { it.displayId == result.acceptedDisplayId }
        }
        override fun virtualLaunchError(code: String, snapshot: VirtualDisplaySnapshot?) = AgentVirtualDisplayResultContract.failure(code, snapshot)
        override fun startOnMainDisplay(context: Context, intent: Intent): Int {
            assertSame(launchContext, context)
            mainLaunchCalls++
            return android.view.Display.DEFAULT_DISPLAY
        }
        override fun addDisplaySessions(result: JSONObject) = result
        override fun logAppStarted(canvas: String, displayId: Int) = Unit
    }
}
