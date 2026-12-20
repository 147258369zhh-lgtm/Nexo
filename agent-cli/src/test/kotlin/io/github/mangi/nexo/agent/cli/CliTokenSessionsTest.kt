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
}
