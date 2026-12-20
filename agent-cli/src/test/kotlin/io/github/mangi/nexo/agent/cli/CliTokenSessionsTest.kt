package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CliTokenSessionsTest {
    private val read = CliBridgeCommand("memory", "search", "Search", dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY)
    private val send = CliBridgeCommand("bus", "call", "Send", EffectClass.EXTERNAL_SIDE_EFFECT)

    private fun CliTokenSessions.bind(run: String) = checkNotNull(
        authenticate("Bearer " + issueScopedToken(PolicyOrigin.LOCAL_USER, runId = run)),
    )

    @Test fun readTaintsOtherTokensInTheSameRunEvenAfterRevocation() = runBlocking {
        val sessions = CliTokenSessions { _, _ -> error("local request") }
        val first = sessions.bind("one")
        val second = sessions.bind("one")
        val other = sessions.bind("two")
        sessions.recordSuccess(first, CliBridgeRequest("memory", "search"), read)
        sessions.revokeToken(first.token)
        assertNull(sessions.authenticate("Bearer " + first.token))
        val call = CliBridgeRequest("bus", "call")
        assertEquals(DataSensitivity.PRIVATE_READ_ONLY, sessions.buildPolicyRequest(second, call, send, emptySet()).dataSensitivity)
        assertEquals(DataSensitivity.NORMAL, sessions.buildPolicyRequest(other, call, send, emptySet()).dataSensitivity)
        assertNull(CliTokenSessions { _, _ -> null }.authenticate("Bearer " + second.token))
    }

    @Test fun callerCannotDowngradeCommandSensitivity() = runBlocking {
        val sessions = CliTokenSessions { _, _ -> null }
        val binding = sessions.bind("one")
        val request = CliBridgeRequest("memory", "search", args = mapOf("sensitivity" to "normal"))
        assertEquals(DataSensitivity.PRIVATE_READ_ONLY,
            sessions.buildPolicyRequest(binding, request, read, emptySet()).dataSensitivity)
    }

    @Test fun nestedPrivateReadsUseCanonicalClassifierAndPropagateToRun() = runBlocking {
        var runSensitive = false
        val boundary = CliRunBoundary(
            active = { true }, allows = { true }, mode = { null },
            sensitive = { runSensitive }, recordPrivateRead = { runSensitive = true }, onFinish = {},
        )
        val sessions = CliTokenSessions { _, _ -> null }
        val token = sessions.issueScopedToken(PolicyOrigin.LOCAL_USER, runId = "run", boundary = boundary)
        val binding = checkNotNull(sessions.authenticate("Bearer $token"))
        val command = CliBridgeCommand("bus", "call", "Call")
        val request = CliBridgeRequest("bus", "call", args = mapOf("tool" to "read_sms_code"))
        val policy = sessions.buildPolicyRequest(binding, request, command, emptySet())
        assertEquals(io.github.zhh_lgtm.nexo.kernel.api.HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS, policy.explicitRedLine)
        sessions.recordSuccess(binding, request, command)
        assertTrue(runSensitive)
        assertTrue(sessions.sensitive(binding))
        assertEquals("get_clipboard", CliCommandBoundary.tool(CliBridgeRequest("clipboard", "get")))
    }

    @Test fun runSensitiveStateIsVisibleToNewToken() {
        var runSensitive = false
        val boundary = CliRunBoundary(
            active = { true }, allows = { true }, mode = { null },
            sensitive = { runSensitive }, recordPrivateRead = { runSensitive = true }, onFinish = {},
        )
        val sessions = CliTokenSessions { _, _ -> null }
        val token = sessions.issueScopedToken(PolicyOrigin.LOCAL_USER, runId = "run", boundary = boundary)
        val binding = checkNotNull(sessions.authenticate("Bearer $token"))
        assertFalse(sessions.sensitive(binding))
        runSensitive = true
        assertTrue(sessions.sensitive(binding))
    }

    @Test fun liveGrantIsRecheckedAndHighRiskIsRejectedBeforeLookup() = runBlocking {
        var grant: Boolean? = null
        val checks = mutableListOf<String>()
        val sessions = CliTokenSessions { _, tool -> checks.add(tool); grant }
        val peer = CliTokenBinding("opaque", PolicyOrigin.A2A_REMOTE, "run", a2aPeerAllowedTools = setOf("memory_get"))
        val req = CliBridgeRequest("memory", "search", origin = PolicyOrigin.A2A_REMOTE)
        assertTrue(sessions.buildPolicyRequest(peer, req, read, emptySet()).a2aPeerAllowed == true)
        grant = false
        assertFalse(sessions.buildPolicyRequest(peer, req, read, emptySet()).a2aPeerAllowed == true)
        val highRisk = read.copy(effectClass = EffectClass.HIGH_RISK)
        assertFalse(sessions.buildPolicyRequest(peer, req, highRisk, emptySet()).a2aPeerAllowed == true)
        assertEquals(listOf("memory_get", "memory_get"), checks)
        grant = null
        assertFalse(sessions.buildPolicyRequest(peer.copy(a2aPeerAllowedTools = null), req, read, emptySet()).a2aPeerAllowed == true)
    }

    @Test fun cancellationFromLiveLookupIsPropagated() {
        val cancel = CancellationException("cancel")
        val sessions = CliTokenSessions { _, _ -> throw cancel }
        val peer = CliTokenBinding("opaque", PolicyOrigin.A2A_REMOTE, "run")
        val caught = assertThrows(CancellationException::class.java) {
            runBlocking {
                sessions.buildPolicyRequest(peer, CliBridgeRequest("memory", "search", origin = peer.origin), read, emptySet())
            }
        }
        assertSame(cancel, caught)
    }
    @Test fun workflowStatusRequiresBothToolsAndLiveGrants() = runBlocking {
        val grants = mutableMapOf("plan_manage" to true, "goal_manage" to true)
        val sessions = CliTokenSessions { _, tool -> grants[tool] }
        val request = CliBridgeRequest("workflow", "status", origin = PolicyOrigin.A2A_REMOTE)
        val command = CliBridgeCommand("workflow", "status", "Status")
        val peer = CliTokenBinding("opaque", PolicyOrigin.A2A_REMOTE, "run",
            a2aPeerAllowedTools = setOf("plan_manage", "goal_manage"))
        assertEquals(setOf("plan_manage", "goal_manage"), CliCommandBoundary.tools(request))
        assertTrue(sessions.isA2aPeerAllowed(peer, request, command))
        grants["goal_manage"] = false
        assertFalse(sessions.isA2aPeerAllowed(peer, request, command))
        assertFalse(sessions.isA2aPeerAllowed(peer.copy(a2aPeerAllowedTools = setOf("plan_manage")), request, command))
    }

    @Test fun deviceActionsMapToActualTools() {
        val mappings = mapOf(
            "env" to "get_device_environment", "memory-apps" to "top_memory_apps",
            "storage-apps" to "top_storage_apps", "alarms" to "list_alarms",
            "display" to "get_display_state", "sound" to "get_sound_state",
            "flashlight" to "get_flashlight", "inspect-app" to "inspect_app", "logcat" to "get_logcat",
            "set-flashlight" to "set_flashlight", "set-volume" to "set_volume",
            "set-brightness" to "set_brightness", "set-dnd" to "set_do_not_disturb",
            "set-alarm" to "set_alarm", "set-timer" to "set_timer",
        )
        mappings.forEach { (action, expected) ->
            assertEquals(expected, CliCommandBoundary.tool(CliBridgeRequest("device", action)))
        }
        assertEquals("search_call_history", CliCommandBoundary.tool(CliBridgeRequest("personal", "calls")))
        assertEquals("search_calendar_events", CliCommandBoundary.tool(CliBridgeRequest("calendar", "events")))
    }

}
