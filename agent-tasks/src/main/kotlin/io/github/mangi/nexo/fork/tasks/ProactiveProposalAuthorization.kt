package io.github.mangi.nexo.fork.tasks

import io.github.zhh_lgtm.nexo.approval.ApprovalJsonDigest
import io.github.zhh_lgtm.nexo.approval.HardRedLineDetector
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import java.util.UUID
import org.json.JSONObject

/** Bind approval to the exact stored action, including fallback text and scheduling inputs. */
class ProactiveProposalAuthorization private constructor(
    val proposal: ProactiveProposalEntity,
    val payload: JSONObject,
) {
    val runId = "proactive:${proposal.id}"
    val request: PolicyRequest = policyRequest()
    private val digest by lazy {
        ApprovalJsonDigest.hash(
            JSONObject()
                .put("id", proposal.id)
                .put("createdAt", proposal.createdAt)
                .put("expiresAt", proposal.expiresAt ?: JSONObject.NULL)
                .put("snoozeUntil", proposal.snoozeUntil ?: JSONObject.NULL)
                .put("dedupKey", proposal.dedupKey)
                .put("category", proposal.category)
                .put("action", proposal.actionType)
                .put("payload", proposal.actionPayloadJson)
                .put("title", proposal.title)
                .put("summary", proposal.shortSummary)
                .put("source", proposal.sourcePackage ?: JSONObject.NULL),
        )
    }

    fun isActive(now: Long): Boolean {
        if (proposal.expiresAt?.let { it <= now } == true) return false
        return when (proposal.status) {
            ProactiveProposalStatus.PENDING.name -> true
            ProactiveProposalStatus.SNOOZED.name -> proposal.snoozeUntil?.let { it <= now } ?: true
            else -> false
        }
    }

    private fun matches(item: PendingApprovalItem, now: Long): Boolean =
        item.runId == runId && item.toolName == request.actionName && item.origin == request.origin &&
            item.risk == request.risk && item.redLine == HardRedLineDetector.detect(request) &&
            item.argumentsDigest == digest && item.createdAtMs >= proposal.createdAt &&
            now in item.createdAtMs until item.expiresAtMs && isActive(now)

    fun pending(item: PendingApprovalItem, now: Long): Boolean =
        item.status == PendingApprovalStatus.PENDING && item.decidedAtMs == null && matches(item, now)

    fun approved(item: PendingApprovalItem, now: Long): Boolean {
        val decided = item.decidedAtMs ?: return false
        if (decided !in item.createdAtMs..now || !matches(item, now)) return false
        return when (item.status) {
            PendingApprovalStatus.APPROVED_ONCE -> true
            PendingApprovalStatus.APPROVED_RUN -> item.allowForThisRunOption && item.redLine == null
            else -> false
        }
    }

    fun newRequest(decision: PolicyDecision.AskUser, now: Long, ttlMs: Long): PendingApprovalItem {
        require(isActive(now))
        val approvalId = "proactive-approval-${UUID.randomUUID()}"
        return PendingApprovalItem(
            approvalId = approvalId,
            runId = runId,
            toolName = request.actionName,
            origin = PolicyOrigin.LOCAL_USER,
            risk = request.risk,
            status = PendingApprovalStatus.PENDING,
            title = decision.title,
            who = decision.who,
            what = decision.what,
            target = decision.target,
            reason = decision.reason,
            redLine = decision.redLine,
            allowForThisRunOption = decision.allowForThisRunOption,
            learnable = decision.learnable,
            reasonCode = decision.reasonCode,
            createdAtMs = now,
            expiresAtMs = minOf(proposal.expiresAt ?: Long.MAX_VALUE, now + ttlMs),
            argumentsDigest = digest,
        )
    }

    private fun policyRequest(): PolicyRequest {
        val (risk, effect) = classifyActionRisk(proposal.actionType, payload)
        val sensitivity = if (payload.optBoolean("sensitiveData", false)) {
            DataSensitivity.PRIVATE_READ_ONLY
        } else {
            DataSensitivity.NORMAL
        }
        val actionName = "proactive:${proposal.actionType.lowercase()}"
        return PolicyRequest(
            origin = PolicyOrigin.LOCAL_USER,
            actionName = actionName,
            risk = risk,
            effectClass = effect,
            dataSensitivity = sensitivity,
            runId = runId,
            actorLabel = "主动建议",
            target = proposal.title,
            summary = proposal.shortSummary,
            argumentsSummary = payload.toString().take(240),
            targetPackage = proposal.sourcePackage,
            urlOrRecipient = payload.optString("urlOrRecipient").takeIf(String::isNotBlank),
            explicitUserIntentText = proposal.title,
        )
    }

    private fun classifyActionRisk(actionType: String, payload: JSONObject): Pair<PolicyRisk, EffectClass> =
        when (actionType) {
            ProactiveActions.ACTION_COPY_CODE,
            ProactiveActions.ACTION_OPEN_DIGEST,
            ProactiveActions.ACTION_OPEN_TRAVEL_BRIEF,
            ProactiveActions.ACTION_PREPARE_MEETING_BRIEF,
            ProactiveActions.ACTION_REVIEW_BILL,
            ProactiveActions.ACTION_SCREENSHOT_QUICK_ACTIONS,
            ProactiveActions.ACTION_LOCAL_REVIEW_ONLY,
            ProactiveActions.ACTION_COMMITMENT_FOLLOW_UP,
            ProactiveActions.ACTION_STATUS_ALERT,
            ProactiveActions.ACTION_PROACTIVE_CHECK_IN,
            -> PolicyRisk.READ_ONLY to EffectClass.READ

            ProactiveActions.ACTION_CREATE_REMINDER_TASK,
            ProactiveActions.ACTION_CREATE_ROUTINE_TASK,
            -> PolicyRisk.STANDARD_WRITE to EffectClass.REVERSIBLE_WRITE

            else -> if (payload.optBoolean("externalEgress", false)) {
                PolicyRisk.EXTERNAL_EGRESS to EffectClass.EXTERNAL_SIDE_EFFECT
            } else {
                PolicyRisk.STANDARD_WRITE to EffectClass.REVERSIBLE_WRITE
            }
        }

    companion object {
        fun from(proposal: ProactiveProposalEntity): ProactiveProposalAuthorization? {
            if (proposal.actionType.isBlank() || proposal.id.isBlank()) return null
            val payload = parseProposalPayload(proposal.category, proposal.actionPayloadJson) ?: return null
            return ProactiveProposalAuthorization(proposal, payload)
        }
    }
}
