package io.github.mangi.nexo.agent.permission

import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPermissionPolicyTest {
    @Test fun protectionFailureDoesNotReturnAnEmptySetAndStopSignalsEscape() = kotlinx.coroutines.runBlocking {
        val failed = AgentPermissionPolicy.loadProtectedPackages { throw java.io.IOException("unavailable") }
        org.junit.Assert.assertNull(failed)
        val stopped = kotlinx.coroutines.CancellationException("cancel")
        val result = runCatching { AgentPermissionPolicy.loadProtectedPackages { throw stopped } }
        org.junit.Assert.assertSame(stopped, result.exceptionOrNull())
    }

    @Test
    fun fullAccessAllowsAuthorizedNonRedLineWorkAndStillEnforcesAllFourHardRedLines() {
        // Outside the 4 Hard Red Lines, FULL_ACCESS executes without confirmation dialogs.
        assertFalse(
            AgentPermissionPolicy.requiresManualApproval(
                AgentPermissionMode.FULL_ACCESS,
                EffectClass.HIGH_RISK,
                "delete_file",
                JSONObject().put("path", "/workspace/temp.txt"),
            ),
        )
        assertFalse(
            AgentPermissionPolicy.requiresManualApproval(
                AgentPermissionMode.FULL_ACCESS,
                EffectClass.HIGH_RISK,
                "terminal",
                JSONObject().put("identity", "root").put("command", "ls /data/local/tmp"),
                protectedRootRequest = true,
            ),
        )
        // Generic substrings (budget/price/amount/currency/credits/预算/费用/金额) NEVER trigger RL1!
        assertFalse(
            AgentPermissionPolicy.requiresManualApproval(
                AgentPermissionMode.FULL_ACCESS,
                EffectClass.REVERSIBLE_WRITE,
                "write_file",
                JSONObject().put("path", "/workspace/budget.kt").put("content", "val price = 10; val amount = 20; // 预算 金额"),
            ),
        )
        // Hard Red Line 1 (real payment/transfer capability or payment app/button) ALWAYS prompts even in FULL_ACCESS!
        assertTrue(
            AgentPermissionPolicy.requiresManualApproval(
                AgentPermissionMode.FULL_ACCESS,
                EffectClass.EXTERNAL_SIDE_EFFECT,
                "bank_transfer",
                JSONObject(),
            ),
        )
        assertTrue(
            AgentPermissionPolicy.requiresManualApproval(
                AgentPermissionMode.FULL_ACCESS,
                EffectClass.GUI_ACTION,
                "tap_element",
                JSONObject().put("package", "com.eg.android.AlipayGphone").put("button", "立即支付"),
            ),
        )
        // Hard Red Line 2 (mass destruction) ALWAYS prompts even in FULL_ACCESS!
        assertTrue(
            AgentPermissionPolicy.requiresManualApproval(
                AgentPermissionMode.FULL_ACCESS,
                EffectClass.HIGH_RISK,
                "terminal",
                JSONObject().put("command", "rm -rf /sdcard"),
            ),
        )
        // Hard Red Line 3 (unsolicited social send) ALWAYS prompts even in FULL_ACCESS!
        assertTrue(
            AgentPermissionPolicy.requiresManualApproval(
                AgentPermissionMode.FULL_ACCESS,
                EffectClass.EXTERNAL_SIDE_EFFECT,
                "send_sms",
                JSONObject().put("text", "hello"),
                explicitUserIntentText = "帮我查一下今天的日程",
            ),
        )
    }

    @Test
    fun smartModeAutomatesStandardWritesButPromptsHighRiskDestructiveExternalAndProtectedRoot() {
        assertFalse(
            AgentPermissionPolicy.requiresManualApproval(
                AgentPermissionMode.SMART_APPROVAL,
                EffectClass.IDEMPOTENT_WRITE,
                "write_file",
                JSONObject().put("path", "/workspace/a.txt"),
            ),
        )
        assertFalse(
            AgentPermissionPolicy.requiresManualApproval(
                AgentPermissionMode.SMART_APPROVAL,
                EffectClass.GUI_ACTION,
                "tap",
                JSONObject(),
            ),
        )
        assertFalse(
            AgentPermissionPolicy.requiresManualApproval(
                AgentPermissionMode.SMART_APPROVAL,
                EffectClass.NON_IDEMPOTENT_WRITE,
                "move_file",
                JSONObject(),
            ),
        )
        assertTrue(
            AgentPermissionPolicy.requiresManualApproval(
                AgentPermissionMode.SMART_APPROVAL,
                EffectClass.HIGH_RISK,
                "terminal",
                JSONObject().put("identity", "root"),
                protectedRootRequest = true,
            ),
        )
        assertTrue(
            AgentPermissionPolicy.requiresManualApproval(
                AgentPermissionMode.SMART_APPROVAL,
                EffectClass.EXTERNAL_SIDE_EFFECT,
                "publish",
                JSONObject(),
            ),
        )
    }

    @Test
    fun manualModeAllowsOnlyReadsAndPromptsAllWritesHighRiskAndExternalWork() {
        assertFalse(
            AgentPermissionPolicy.requiresManualApproval(
                AgentPermissionMode.MANUAL_APPROVAL,
                EffectClass.READ,
                "read_file",
                JSONObject(),
            ),
        )
        listOf(
            EffectClass.REVERSIBLE_WRITE,
            EffectClass.IDEMPOTENT_WRITE,
            EffectClass.GUI_ACTION,
            EffectClass.NON_IDEMPOTENT_WRITE,
            EffectClass.DESTRUCTIVE,
            EffectClass.EXTERNAL_SIDE_EFFECT,
            EffectClass.HIGH_RISK,
        ).forEach { effect ->
            assertTrue(
                "MANUAL_APPROVAL must prompt for $effect",
                AgentPermissionPolicy.requiresManualApproval(
                    AgentPermissionMode.MANUAL_APPROVAL,
                    effect,
                    "operation",
                    JSONObject(),
                ),
            )
        }
    }

    @Test
    fun appControlBudgetSettingIsNotFalselyFlaggedAsFinancialRedLine() {
        assertFalse(
            AgentPermissionPolicy.requiresManualAppControl(
                mode = AgentPermissionMode.FULL_ACCESS,
                isWrite = true,
                isConfirm = false,
                capabilityId = "settings.budget",
                arguments = JSONObject().put("cost", 10),
            ),
        )
        assertFalse(
            AgentPermissionPolicy.requiresManualAppControl(
                mode = AgentPermissionMode.SMART_APPROVAL,
                isWrite = true,
                isConfirm = false,
                capabilityId = "settings.budget",
                arguments = JSONObject().put("cost", 10),
            ),
        )
        assertTrue(
            AgentPermissionPolicy.requiresManualAppControl(
                mode = AgentPermissionMode.MANUAL_APPROVAL,
                isWrite = true,
                isConfirm = false,
                capabilityId = "settings.budget",
                arguments = JSONObject().put("cost", 10),
            ),
        )
    }

    @Test
    fun rootIdentityReversibleWritesNeedConfirmationInSmartAndManualModesOnly() {
        val rootWrites = listOf("write_file", "copy_file", "move_file")
        for (tool in rootWrites) {
            val arguments = JSONObject().put("path", "/data/local/tmp/fixture.txt")
            assertTrue(
                "SMART $tool as root",
                AgentPermissionPolicy.requiresManualApproval(
                    AgentPermissionMode.SMART_APPROVAL, EffectClass.REVERSIBLE_WRITE, tool, arguments, protectedRootRequest = true,
                ),
            )
            assertFalse(
                "SMART $tool as user",
                AgentPermissionPolicy.requiresManualApproval(
                    AgentPermissionMode.SMART_APPROVAL, EffectClass.REVERSIBLE_WRITE, tool, arguments, protectedRootRequest = false,
                ),
            )
            assertTrue(
                "MANUAL $tool as user",
                AgentPermissionPolicy.requiresManualApproval(
                    AgentPermissionMode.MANUAL_APPROVAL, EffectClass.REVERSIBLE_WRITE, tool, arguments, protectedRootRequest = false,
                ),
            )
        }
    }

    @Test
    fun confirmOnlyCapabilitiesCannotSkipSmartOrManualApproval() {
        listOf(AgentPermissionMode.SMART_APPROVAL, AgentPermissionMode.MANUAL_APPROVAL).forEach { mode ->
            assertTrue(
                AgentPermissionPolicy.requiresManualAppControl(
                    mode, isWrite = false, isConfirm = true,
                    capabilityId = "settings.memory.clear", arguments = JSONObject(),
                ),
            )
        }
    }
}
