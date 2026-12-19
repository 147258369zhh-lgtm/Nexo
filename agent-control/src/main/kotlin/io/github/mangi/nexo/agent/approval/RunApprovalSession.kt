package io.github.mangi.nexo.agent.approval

import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.zhh_lgtm.nexo.approval.ApprovalActionScope
import io.github.mangi.nexo.agent.control.NexoControlCapabilityInfo
import io.github.mangi.nexo.agent.control.SettingsControlSnapshots
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.ApprovalEvidence
import io.github.zhh_lgtm.nexo.approval.ApprovalReview
import io.github.zhh_lgtm.nexo.approval.ApprovalReviewRouter
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Execution owner, never reachable as a model tool or an authorization-setting capability. */
class RunApprovalSession(
    val store: ApprovalLearningStore,
    val task: String,
    private val project: String,
) {
    private val sessionGrantedTools = ConcurrentHashMap.newKeySet<String>()

    fun scope(
        info: NexoControlCapabilityInfo,
        parameters: JSONObject,
        effect: EffectClass?,
        digest: String?,
        explicit: ApprovalActionScope?,
    ): ApprovalActionScope = explicit ?: ApprovalActionScope(
        info.id,
        "native-android",
        SettingsControlSnapshots.hash(info.parameters),
        effect ?: EffectClass.HIGH_RISK,
        project,
        digest ?: SettingsControlSnapshots.hash(parameters),
        false,
    )

    fun grantForThisRun(runId: String, toolOrCapability: String, scopeKey: String? = null) {
        sessionGrantedTools.add("tool:$toolOrCapability")
        if (!scopeKey.isNullOrBlank()) sessionGrantedTools.add("scope:$scopeKey")
        if (runId.isNotBlank()) RunSessionApprovalGrants.grantForRun(runId, toolOrCapability, scopeKey)
    }

    fun isGrantedForThisRun(runId: String, toolOrCapability: String, scopeKey: String? = null): Boolean {
        if ("tool:$toolOrCapability" in sessionGrantedTools) return true
        if (!scopeKey.isNullOrBlank() && "scope:$scopeKey" in sessionGrantedTools) return true
        return RunSessionApprovalGrants.isGrantedForRun(runId, toolOrCapability, scopeKey)
    }

    fun hasLearnedPreference(scope: ApprovalActionScope, nowMs: Long = System.currentTimeMillis()): Boolean {
        val pref = store.matching(scope) ?: return false
        return ApprovalEvidence(pref.approvals, pref.refusals, pref.expiresAt, pref.revoked, pref.isCandidate)
            .qualifiesForSmartAutoAllow(nowMs)
    }

    fun hasPriorBlock(scope: ApprovalActionScope): Boolean {
        val pref = store.matching(scope) ?: return false
        return pref.revoked || pref.refusals > 0
    }

    /** Deterministic local review (0 LLM calls). Red lines never auto-allow. */
    fun review(
        mode: AgentPermissionMode,
        scope: ApprovalActionScope,
        redLine: HardRedLine? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): ApprovalReview = ApprovalReviewRouter.review(
        mode = mode,
        scopeLearnable = scope.learnable && redLine == null,
        matchingEvidence = {
            store.matching(scope)?.let {
                ApprovalEvidence(it.approvals, it.refusals, it.expiresAt, it.revoked, it.isCandidate)
            }
        },
        redLine = redLine,
        nowMs = nowMs,
    )
}
