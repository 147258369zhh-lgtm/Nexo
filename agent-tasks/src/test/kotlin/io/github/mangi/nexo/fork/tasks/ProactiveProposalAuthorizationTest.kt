package io.github.mangi.nexo.fork.tasks

import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProactiveProposalAuthorizationTest {
    private val proposal = ProactiveProposalEntity(
        id = "one",
        dedupKey = "reminder",
        category = ProactiveProposalCategory.NOTEBOOK.name,
        urgency = ProactiveProposalUrgency.NORMAL.name,
        deliveryMode = ProactiveDeliveryMode.CARD_ONLY.name,
        status = ProactiveProposalStatus.PENDING.name,
        title = "Reminder",
        shortSummary = "Today",
        actionType = ProactiveActions.ACTION_CREATE_REMINDER_TASK,
        actionPayloadJson = JSONObject().put("quote", "one").toString(),
        createdAt = 10,
        expiresAt = 30,
    )

    private fun action(value: ProactiveProposalEntity = proposal) =
        requireNotNull(ProactiveProposalAuthorization.from(value))

    @Test
    fun requiresExactIdentityPayloadAndDecisionAndCapsLifetime() {
        val gate = action()
        val ask = PolicyEngine.evaluate(gate.request, AgentPermissionMode.MANUAL_APPROVAL) as PolicyDecision.AskUser
        val item = gate.newRequest(ask, 11L, 100L)
        assertEquals(30L, item.expiresAtMs)
        assertTrue(gate.pending(item, 12L))
        assertFalse(gate.approved(item, 12L))
        val grant = item.copy(status = PendingApprovalStatus.APPROVED_ONCE, decidedAtMs = 12L)
        assertTrue(gate.approved(grant, 12L))
        assertTrue(gate.approved(grant.copy(status = PendingApprovalStatus.APPROVED_RUN), 12L))
        assertFalse(gate.approved(grant, 30L))
        assertFalse(gate.approved(grant.copy(expiresAtMs = 13L), 13L))
        assertFalse(gate.approved(grant.copy(decidedAtMs = 13L), 12L))
        assertFalse(gate.approved(grant.copy(decidedAtMs = null), 12L))
        assertFalse(gate.approved(grant.copy(argumentsDigest = null), 12L))
        assertFalse(gate.approved(grant.copy(toolName = "another"), 12L))
        assertFalse(gate.approved(grant.copy(runId = "proactive:two"), 12L))
        assertFalse(gate.approved(grant.copy(origin = PolicyOrigin.PLUGIN_RUNTIME), 12L))
        assertFalse(gate.approved(grant.copy(risk = PolicyRisk.READ_ONLY), 12L))
        assertFalse(gate.approved(grant.copy(status = PendingApprovalStatus.REJECTED), 12L))
        assertFalse(action(proposal.copy(title = "changed")).approved(grant, 12L))
        assertFalse(action(proposal.copy(actionPayloadJson = "{}")).approved(grant, 12L))
    }

    @Test
    fun rejectsMalformedPayloadTerminalUnknownAndSleepingRows() {
        assertNull(ProactiveProposalAuthorization.from(proposal.copy(actionPayloadJson = "{")))
        assertNull(ProactiveProposalAuthorization.from(proposal.copy(actionPayloadJson = "{}{}")))
        for (status in listOf("EXECUTED", "EXPIRED", "DISMISSED", "ACCEPTED", "unknown")) {
            assertFalse(action(proposal.copy(status = status)).isActive(11L))
        }
        val snoozed = action(proposal.copy(status = "SNOOZED", snoozeUntil = 20L))
        assertFalse(snoozed.isActive(19L))
        assertTrue(snoozed.isActive(20L))
        assertFalse(snoozed.isActive(30L))
    }

    @Test
    fun sensitiveEgressCannotUseARunGrantOrMissingRedLine() {
        val gate = action(proposal.copy(
            actionType = "SYNC_EXTERNAL",
            actionPayloadJson = JSONObject().put("sensitiveData", true).put("externalEgress", true).toString(),
        ))
        val ask = PolicyEngine.evaluate(gate.request, AgentPermissionMode.FULL_ACCESS) as PolicyDecision.AskUser
        val once = gate.newRequest(ask, 11L, 10L).copy(status = PendingApprovalStatus.APPROVED_ONCE, decidedAtMs = 12L)
        assertTrue(gate.approved(once, 12L))
        assertFalse(gate.approved(once.copy(redLine = null), 12L))
        assertFalse(gate.approved(once.copy(status = PendingApprovalStatus.APPROVED_RUN, allowForThisRunOption = true), 12L))
    }
}
