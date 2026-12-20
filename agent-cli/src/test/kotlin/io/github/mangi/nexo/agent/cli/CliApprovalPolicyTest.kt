package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CliApprovalPolicyTest {
    @Test fun unavailableProtectedPackagesBlockBothRoutesBeforeAnyGrantIsChecked() = runBlocking {
        val steps = mutableListOf<String>()
        val policy = CliApprovalPolicy(
            sessions = CliTokenSessions { _, _ -> error("unexpected lookup") },
            permissionModeProvider = { steps.add("mode"); AgentPermissionMode.FULL_ACCESS },
            loadProtectedPackages = { steps.add("packages"); null },
            protectedPackagesUnavailable = PolicyDecision.Deny("PROTECTED_PACKAGES_UNAVAILABLE", "unavailable"),
            canonicalDigest = { error("unexpected digest") },
            learnedPreference = { error("unexpected preference") },
            approvalRecorder = null,
            approvalTtlMs = 60_000,
            persist = { error("unexpected approval") },
        )
        for (proxy in listOf(false, true)) {
            val reply = policy.authorize(
                CliTokenBinding("opaque", PolicyOrigin.A2A_REMOTE, "run"),
                CliBridgeRequest("llm", "models", origin = PolicyOrigin.A2A_REMOTE),
                CliBridgeCommand("llm", "models", "List"), proxy,
            ) { error("unexpected execution") }
            assertEquals(403, reply.statusCode)
            assertEquals(CliBridgeResponse.EXIT_POLICY_DENIED, reply.exitCode)
            assertTrue(reply.body.contains("PROTECTED_PACKAGES_UNAVAILABLE"))
        }
        assertEquals(listOf("mode", "packages", "mode", "packages"), steps)
    }
}
