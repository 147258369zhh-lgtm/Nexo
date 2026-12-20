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
        val sessions = CliTokenSessions { _, _ -> error("unexpected lookup") }
        val token = sessions.issueScopedToken(PolicyOrigin.A2A_REMOTE, runId = "run")
        val binding = checkNotNull(sessions.authenticate("Bearer $token"))
        val policy = CliApprovalPolicy(
            sessions = sessions,
            permissionModeProvider = { steps.add("mode"); AgentPermissionMode.FULL_ACCESS },
            loadProtectedPackages = { steps.add("packages"); null },
            protectedPackagesUnavailable = PolicyDecision.Deny("PROTECTED_PACKAGES_UNAVAILABLE", "unavailable"),
            canonicalDigest = { error("unexpected digest") },
            learnedPreference = { error("unexpected preference") },
            approvalRecorder = null,
            approvalTtlMs = 60_000,
            persist = { error("unexpected approval") },
            globalAllows = { true },
        )
        for (proxy in listOf(false, true)) {
            val reply = policy.authorize(
                binding,
                CliBridgeRequest("llm", "models", origin = PolicyOrigin.A2A_REMOTE),
                CliBridgeCommand("llm", "models", "List"), proxy,
            ) { error("unexpected execution") }
            assertEquals(403, reply.statusCode)
            assertEquals(CliBridgeResponse.EXIT_POLICY_DENIED, reply.exitCode)
            assertTrue(reply.body.contains("PROTECTED_PACKAGES_UNAVAILABLE"))
        }
        assertEquals(listOf("mode", "packages", "mode", "packages"), steps)
    }
    @Test fun rechecksLiveGrantAndRunStateAfterSuspendingLookups() = runBlocking {
        var checks = 0
        var active = true
        var global = true
        var mode = AgentPermissionMode.FULL_ACCESS
        val sessions = CliTokenSessions { _, _ -> checks++; checks == 1 }
        val boundary = CliRunBoundary(
            active = { active }, allows = { global }, mode = { null },
            sensitive = { false }, recordPrivateRead = {}, onFinish = {},
        )
        val token = sessions.issueScopedToken(PolicyOrigin.A2A_REMOTE, runId = "run",
            a2aPeerAllowedTools = setOf("plan_manage"), boundary = boundary)
        val binding = checkNotNull(sessions.authenticate("Bearer $token"))
        val policy = CliApprovalPolicy(
            sessions = sessions, permissionModeProvider = { mode }, loadProtectedPackages = { emptySet() },
            protectedPackagesUnavailable = PolicyDecision.Deny("UNAVAILABLE", "unavailable"),
            canonicalDigest = { "digest" }, learnedPreference = { false }, approvalRecorder = null,
            approvalTtlMs = 60_000, persist = {}, globalAllows = { global },
        )
        val request = CliBridgeRequest("workflow", "plan", origin = PolicyOrigin.A2A_REMOTE)
        val command = CliBridgeCommand("workflow", "plan", "Plan")
        val reply = policy.authorize(binding, request, command, false) { error("must not execute") }
        assertEquals(403, reply.statusCode)
        assertEquals(2, checks)

        // Change state during the live-grant lookup and ensure the final checks see it.
        for (change in listOf<() -> Unit>({ active = false }, { global = false }, { mode = AgentPermissionMode.MANUAL_APPROVAL })) {
            active = true
            global = true
            mode = AgentPermissionMode.FULL_ACCESS
            var lookups = 0
            val changingSessions = CliTokenSessions { _, _ ->
                lookups++
                if (lookups == 2) change()
                true
            }
            val changingToken = changingSessions.issueScopedToken(PolicyOrigin.A2A_REMOTE, runId = "run",
                a2aPeerAllowedTools = setOf("plan_manage"), boundary = boundary)
            val changingBinding = checkNotNull(changingSessions.authenticate("Bearer $changingToken"))
            val changingPolicy = CliApprovalPolicy(
                sessions = changingSessions, permissionModeProvider = { mode }, loadProtectedPackages = { emptySet() },
                protectedPackagesUnavailable = PolicyDecision.Deny("UNAVAILABLE", "unavailable"),
                canonicalDigest = { "digest" }, learnedPreference = { false }, approvalRecorder = null,
                approvalTtlMs = 60_000, persist = {}, globalAllows = { global },
            )
            val result = changingPolicy.authorize(changingBinding, request, command, false) { OpenAiProxyReply(200, body = "ok") }
            assertEquals(403, result.statusCode)
        }
    }

}
