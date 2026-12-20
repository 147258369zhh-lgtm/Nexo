package io.github.zhh_lgtm.nexo.approval

import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PolicyEngineMatrixTest {
    @Test fun gitRemoteAndRestoreNeverInheritRunApproval() {
        for (mode in AgentPermissionMode.entries) {
            val request = PolicyRequest(PolicyOrigin.LOCAL_USER, "project_git", PolicyRisk.EXTERNAL_EGRESS,
                runSessionGranted = true, extraTags = setOf("project_confirm_once"))
            val ask = PolicyEngine.evaluate(request, mode) as PolicyDecision.AskUser
            assertEquals("PROJECT_CONFIRM_ONCE", ask.reasonCode)
            assertFalse(ask.allowForThisRunOption)
            assertFalse(ask.learnable)
            val red = request.copy(explicitRedLine = HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS)
            assertEquals(red.explicitRedLine, (PolicyEngine.evaluate(red, mode) as PolicyDecision.AskUser).redLine)
        }
    }


    @Test
    fun exhaustiveMatrixAcrossOriginsModesRisksAndSensitivities() {
        for (origin in PolicyOrigin.entries) {
            for (mode in AgentPermissionMode.entries) {
                for (risk in PolicyRisk.entries) {
                    for (sensitivity in DataSensitivity.entries) {
                        val effect = when (risk) {
                            PolicyRisk.READ_ONLY -> EffectClass.READ
                            PolicyRisk.STANDARD_WRITE -> EffectClass.REVERSIBLE_WRITE
                            PolicyRisk.HIGH_RISK_IRREVERSIBLE -> EffectClass.HIGH_RISK
                            PolicyRisk.EXTERNAL_EGRESS -> EffectClass.EXTERNAL_SIDE_EFFECT
                        }
                        val req = PolicyRequest(
                            origin = origin,
                            actionName = "matrix_action",
                            risk = risk,
                            effectClass = effect,
                            dataSensitivity = sensitivity,
                            a2aPeerAllowed = true,
                        )
                        val decision = PolicyEngine.evaluate(req, mode)

                        // RL4: PRIVATE_READ_ONLY + EXTERNAL_EGRESS ALWAYS asks user in EVERY mode & origin.
                        if (sensitivity == DataSensitivity.PRIVATE_READ_ONLY && risk == PolicyRisk.EXTERNAL_EGRESS) {
                            val ask = decision as PolicyDecision.AskUser
                            assertEquals(HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS, ask.redLine)
                            assertFalse(ask.allowForThisRunOption)
                            assertFalse(ask.learnable)
                            continue
                        }

                        if (origin == PolicyOrigin.MCP_REMOTE) {
                            val repeated = PolicyEngine.evaluate(req.copy(runSessionGranted = true,
                                hasLearnedUserPreference = true), mode)
                            assertEquals(decision, repeated)
                            if (risk == PolicyRisk.READ_ONLY) assertTrue(decision is PolicyDecision.Allow)
                            else {
                                val ask = decision as PolicyDecision.AskUser
                                assertFalse(ask.allowForThisRunOption)
                                assertFalse(ask.learnable)
                            }
                            continue
                        }
                        val effectiveMode = if (origin == PolicyOrigin.A2A_REMOTE && mode == AgentPermissionMode.FULL_ACCESS) {
                            AgentPermissionMode.SMART_APPROVAL
                        } else mode

                        when (effectiveMode) {
                            AgentPermissionMode.FULL_ACCESS -> {
                                assertTrue("$origin/$mode/$risk/$sensitivity", decision is PolicyDecision.Allow)
                            }
                            AgentPermissionMode.SMART_APPROVAL -> {
                                if (risk == PolicyRisk.READ_ONLY || risk == PolicyRisk.STANDARD_WRITE) {
                                    assertTrue("$origin/$mode/$risk/$sensitivity", decision is PolicyDecision.Allow)
                                } else {
                                    assertTrue("$origin/$mode/$risk/$sensitivity", decision is PolicyDecision.AskUser)
                                }
                            }
                            AgentPermissionMode.MANUAL_APPROVAL -> {
                                if (risk == PolicyRisk.READ_ONLY) {
                                    assertTrue("$origin/$mode/$risk/$sensitivity", decision is PolicyDecision.Allow)
                                } else {
                                    val ask = decision as PolicyDecision.AskUser
                                    assertEquals("$origin/$mode/$risk/$sensitivity", origin != PolicyOrigin.A2A_REMOTE, ask.allowForThisRunOption)
                                    assertFalse("$origin/$mode/$risk/$sensitivity", ask.learnable)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun allFourHardRedLinesAlwaysAskUserAcrossAllModesAndNeverLearnOrRunGrant() {
        val redLineRequests = listOf(
            HardRedLine.FINANCIAL_TRANSACTION to PolicyRequest(
                origin = PolicyOrigin.LOCAL_USER,
                actionName = "tap_element",
                risk = PolicyRisk.STANDARD_WRITE,
                targetPackage = "com.eg.android.AlipayGphone",
                buttonOrControlLabel = "立即支付",
                runSessionGranted = true,
                hasLearnedUserPreference = true,
            ),
            HardRedLine.MASS_IRREVERSIBLE_DESTRUCTION to PolicyRequest(
                origin = PolicyOrigin.LOCAL_USER,
                actionName = "terminal",
                risk = PolicyRisk.HIGH_RISK_IRREVERSIBLE,
                argumentsSummary = """{"command":"rm -rf /sdcard"}""",
                runSessionGranted = true,
                hasLearnedUserPreference = true,
            ),
            HardRedLine.UNSOLICITED_SOCIAL_MESSAGE to PolicyRequest(
                origin = PolicyOrigin.LOCAL_USER,
                actionName = "send_sms",
                risk = PolicyRisk.EXTERNAL_EGRESS,
                explicitUserIntentText = "帮我查一下今天的天气",
                runSessionGranted = true,
                hasLearnedUserPreference = true,
            ),
            HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS to PolicyRequest(
                origin = PolicyOrigin.LOCAL_USER,
                actionName = "web_search",
                risk = PolicyRisk.EXTERNAL_EGRESS,
                dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
                runSessionGranted = true,
                hasLearnedUserPreference = true,
            ),
        )
        for ((expectedRedLine, req) in redLineRequests) {
            for (mode in AgentPermissionMode.entries) {
                val decision = PolicyEngine.evaluate(req, mode)
                assertTrue("Expected AskUser for $expectedRedLine in $mode", decision is PolicyDecision.AskUser)
                val ask = decision as PolicyDecision.AskUser
                assertEquals(expectedRedLine, ask.redLine)
                assertFalse("Red line must never allow FOR_THIS_RUN", ask.allowForThisRunOption)
                assertFalse("Red line must never be learnable", ask.learnable)
            }
        }
    }

    @Test
    fun a2aRemoteNeverInheritsFullAccessAndRespectsPeerAllowlist() {
        val allowedHighRisk = PolicyRequest(
            origin = PolicyOrigin.A2A_REMOTE,
            actionName = "terminal",
            risk = PolicyRisk.HIGH_RISK_IRREVERSIBLE,
            a2aPeerAllowed = true,
            a2aPeerId = "peer-1",
        )
        val decision = PolicyEngine.evaluate(allowedHighRisk, AgentPermissionMode.FULL_ACCESS)
        assertTrue(decision is PolicyDecision.AskUser)
        assertFalse((decision as PolicyDecision.AskUser).learnable)
        assertFalse(decision.allowForThisRunOption)

        for (mode in AgentPermissionMode.entries) {
            val repeated = PolicyEngine.evaluate(
                allowedHighRisk.copy(runSessionGranted = true, hasLearnedUserPreference = true), mode,
            ) as PolicyDecision.AskUser
            assertFalse(repeated.allowForThisRunOption)
            assertFalse(repeated.learnable)
        }

        val disallowed = allowedHighRisk.copy(a2aPeerAllowed = false)
        val denied = PolicyEngine.evaluate(disallowed, AgentPermissionMode.FULL_ACCESS)
        assertTrue(denied is PolicyDecision.Deny)
        assertEquals("A2A_PEER_TOOL_NOT_ALLOWED", (denied as PolicyDecision.Deny).reasonCode)
    }

    @Test
    fun hardInvariantsAlwaysDenyAcrossEveryMode() {
        val selfElevation = PolicyRequest(
            origin = PolicyOrigin.LOCAL_USER,
            actionName = "settings.agent_permission",
            risk = PolicyRisk.HIGH_RISK_IRREVERSIBLE,
            isSelfPermissionElevation = true,
        )
        val forbiddenPlugin = PolicyRequest(
            origin = PolicyOrigin.PLUGIN_RUNTIME,
            actionName = "root.exec",
            risk = PolicyRisk.HIGH_RISK_IRREVERSIBLE,
            isForbiddenPluginHost = true,
            pluginDeniedSettingsRoute = "plugin2/demo",
        )
        for (mode in AgentPermissionMode.entries) {
            val d1 = PolicyEngine.evaluate(selfElevation, mode) as PolicyDecision.Deny
            assertEquals("PERMISSION_MODE_LOCAL_USER_ONLY", d1.reasonCode)

            val d2 = PolicyEngine.evaluate(forbiddenPlugin, mode) as PolicyDecision.Deny
            assertEquals("PLUGIN_FORBIDDEN_HOST", d2.reasonCode)
            assertEquals("plugin2/demo", d2.settingsRoute)
        }
    }

    @Test
    fun smartModeLearnedPreferenceAutoAllowsAndPriorBlockOverrides() {
        val base = PolicyRequest(
            origin = PolicyOrigin.LOCAL_USER,
            actionName = "delete_file",
            risk = PolicyRisk.HIGH_RISK_IRREVERSIBLE,
            target = "/workspace/temp.txt",
            learnableScope = true,
            hasLearnedUserPreference = true,
        )
        val allowed = PolicyEngine.evaluate(base, AgentPermissionMode.SMART_APPROVAL)
        assertTrue(allowed is PolicyDecision.Allow)
        assertEquals("SMART_LEARNED_PREFERENCE", (allowed as PolicyDecision.Allow).reasonCode)

        val blocked = PolicyEngine.evaluate(base.copy(hasPriorRefusalOrRevocation = true), AgentPermissionMode.SMART_APPROVAL)
        assertTrue(blocked is PolicyDecision.AskUser)
        assertEquals("SMART_PRIOR_BLOCK", (blocked as PolicyDecision.AskUser).reasonCode)
    }

    @Test
    fun manualModeHonorsForThisRunSessionGrantOutsideRedLines() {
        val writeReq = PolicyRequest(
            origin = PolicyOrigin.LOCAL_USER,
            actionName = "write_file",
            risk = PolicyRisk.STANDARD_WRITE,
            target = "/workspace/a.kt",
        )
        val first = PolicyEngine.evaluate(writeReq, AgentPermissionMode.MANUAL_APPROVAL)
        assertTrue(first is PolicyDecision.AskUser)
        assertTrue((first as PolicyDecision.AskUser).allowForThisRunOption)

        val granted = PolicyEngine.evaluate(writeReq.copy(runSessionGranted = true), AgentPermissionMode.MANUAL_APPROVAL)
        assertTrue(granted is PolicyDecision.Allow)
        assertEquals("MANUAL_RUN_SESSION_GRANT", (granted as PolicyDecision.Allow).reasonCode)
    }
}
