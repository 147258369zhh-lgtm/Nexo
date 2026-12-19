package io.github.mangi.nexo.fork.tasks

import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationStepApprovalTest {
    private val call = AutomationStepApproval("task", "step", "sync", "digest", PolicyRisk.STANDARD_WRITE, null)
    private val once = PendingApprovalItem(
        approvalId = "once", runId = "task", toolName = "sync", origin = PolicyOrigin.AUTOMATION_TASK,
        risk = PolicyRisk.STANDARD_WRITE, status = PendingApprovalStatus.APPROVED_ONCE,
        title = "sync", who = "workflow", what = "write", target = "local", reason = "manual",
        toolCallId = "step", scopeKey = call.scopeKey, argumentsDigest = call.argumentsDigest,
        createdAtMs = 100, expiresAtMs = 200, decidedAtMs = 110, grantScope = ApprovalGrantScope.ONCE,
    )

    @Test
    fun standalonePluginRecoveryRequiresAnExplicitUnstartedCursorAndExactDefinition() {
        val def = AgentTaskDefinitionEntity(
            "def", "sync", AgentTaskRunKind.CHAT, "default", "sync",
            policyJson = """{"pluginAction":{"pluginId":"dev.p","handler":"sync"}}""",
            createdAt = 10, updatedAt = 10,
        )
        val cursor = WorkflowCheckpoint(
            definitionFingerprint = def.workflowFingerprint(), pendingApprovalId = "auto-appr-current",
        )
        val run = AgentTaskRunEntity(
            "task", def.id, null, 10, 1, "manual:test", AgentTaskState.WAITING_AUTH,
            createdAt = 10, updatedAt = 10, workflowCheckpointJson = cursor.json(),
        )
        assertTrue(suspendedStep(run, def)?.second?.id == "plugin_action")
        val missing = org.json.JSONObject(cursor.json()).apply { remove("stepStarted") }.toString()
        for (raw in listOf(missing, cursor.json() + "{}", cursor.copy(stepStarted = true).json(),
                cursor.copy(nextStepIndex = 1).json(), cursor.copy(pendingApprovalId = "cli-apr-1").json())) {
            assertTrue(suspendedStep(run.copy(workflowCheckpointJson = raw), def) == null)
        }
        assertTrue(suspendedStep(run, def.copy(promptTemplate = "changed")) == null)
        assertTrue(suspendedStep(run.copy(state = AgentTaskState.WAITING_INPUT), def) == null)
    }

    @Test
    fun oneShotRequiresExactTicketIdentityScopeArgumentsAndRisk() {
        assertTrue(call.allows(once, "once", 110))
        assertFalse(call.allows(once, null, 110))
        assertFalse(call.allows(once, "other", 110))
        listOf(
            once.copy(runId = "other"), once.copy(origin = PolicyOrigin.LOCAL_USER), once.copy(toolCallId = "other"),
            once.copy(scopeKey = null), once.copy(toolName = "other"), once.copy(risk = PolicyRisk.EXTERNAL_EGRESS),
            once.copy(argumentsDigest = null), once.copy(argumentsDigest = ""), once.copy(argumentsDigest = "other"),
            once.copy(redLine = HardRedLine.FINANCIAL_TRANSACTION), once.copy(grantScope = ApprovalGrantScope.FOR_THIS_RUN),
        ).forEach { assertFalse(call.allows(it, "once", 110)) }
    }

    @Test
    fun pendingCancelledRejectedMissingOrInvalidDecisionNeverExecutes() {
        for (state in listOf(
            PendingApprovalStatus.PENDING, PendingApprovalStatus.CANCELLED,
            PendingApprovalStatus.EXPIRED, PendingApprovalStatus.REJECTED,
        )) assertFalse(call.allows(once.copy(status = state), "once", 110))
        assertFalse(call.allows(once.copy(decidedAtMs = null), "once", 110))
        assertFalse(call.allows(once.copy(decidedAtMs = 99), "once", 110))
        assertFalse(call.allows(once, "once", 109))
        assertFalse(call.allows(once, "once", 200))
    }

    @Test
    fun runGrantOnlyCoversMatchingNonRedLineStep() {
        val run = once.copy(
            status = PendingApprovalStatus.APPROVED_RUN,
            grantScope = ApprovalGrantScope.FOR_THIS_RUN,
            allowForThisRunOption = true,
        )
        assertTrue(call.allows(run, null, 110))
        assertFalse(call.allows(run.copy(allowForThisRunOption = false), null, 110))
        val red = HardRedLine.FINANCIAL_TRANSACTION
        val blocked = AutomationStepApproval("task", "step", "sync", "digest", PolicyRisk.STANDARD_WRITE, red)
        assertFalse(blocked.allows(run.copy(redLine = red), "once", 110))
        assertTrue(blocked.allows(once.copy(redLine = red), "once", 110))
    }
}
