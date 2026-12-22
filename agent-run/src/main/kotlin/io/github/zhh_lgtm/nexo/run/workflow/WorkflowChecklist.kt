package io.github.zhh_lgtm.nexo.run.workflow

import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.PlanId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import org.json.JSONObject
import java.util.UUID
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepProgress
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState

/** Tracks checklist progress and preserves interrupted writes until they are verified. */
class WorkflowChecklist(private val runId: String) {
    fun committed(old: PlanDocument?, plan: PlanDocument, args: JSONObject, forget: (String) -> Unit) {
        old?.steps?.forEach { previous ->
            val before = old.progress[previous.id]
            val after = plan.progress[previous.id]
            if (previous !in plan.steps || (before?.state != after?.state &&
                    after?.state in setOf(PlanStepState.PENDING, PlanStepState.RUNNING)) ||
                (before?.recoveryVerification == true && after?.recoveryVerification == false && after.state == PlanStepState.RUNNING)
            ) forget(previous.id)
        }
    }

    fun apply(
        old: PlanDocument?,
        args: JSONObject,
        mode: RunMode,
        review: Boolean,
        canAdopt: Boolean,
        goalId: GoalId? = null,
        verifyLegacyGoal: Boolean = false,
        proposal: String? = null,
        request: String? = null,
        receipt: (String, String) -> String?,
    ): PlanDocument {
        val action = when (val name = args.optString("action").trim().lowercase()) {
            "set", "propose" -> "replace"
            "update_step" -> "progress"
            else -> name
        }
        return when (action) {
            "replace" -> replace(old, args, mode, goalId, review, proposal, request)
            "adopt" -> {
                val previous = checkNotNull(old) { "CHECKLIST_REQUIRED" }
                check(canAdopt) { "CHECKLIST_RESUME_REQUIRES_USER" }
                if (args.has("plan_id") && args.optString("plan_id").isNotBlank()) {
                    check(previous.planId.value == args.getString("plan_id")) { "PLAN_REVISION_CONFLICT" }
                }
                WorkflowStepRecovery.adopt(
                    previous,
                    runId,
                    previous.executionRunId == null && verifyLegacyGoal,
                )
            }
            "progress" -> {
                val plan = old ?: error("CHECKLIST_REQUIRED")
                check(plan.executionRunId == runId) { "CHECKLIST_ADOPT_REQUIRED" }
                check(!review) { "CHECKLIST_REVIEW_ONLY" }
                progress(plan, args, receipt)
            }
            else -> error("UNKNOWN_PLAN_ACTION")
        }
    }

    private fun replace(
        old: PlanDocument?,
        args: JSONObject,
        mode: RunMode,
        goalId: GoalId?,
        review: Boolean,
        proposal: String?,
        request: String?,
    ): PlanDocument {
        val owned = old?.takeIf { it.executionRunId == runId }
        val goalMode = mode == RunMode.GOAL
        if (old != null && owned == null && (goalMode || old.progress.values.any {
                it.recoveryVerification || it.state == PlanStepState.RUNNING
            })) error("CHECKLIST_ADOPT_REQUIRED")
        val rawSteps = args.getJSONArray("steps")
        val incomingSteps = WorkflowPlanJsonCodec.parsePlanSteps(rawSteps)
        val revision = old?.revision ?: 0L
        val expected = if (args.has("expected_revision")) args.getLong("expected_revision") else revision
        // Only older revisions can be merged. A future revision belongs to a different history.
        check(expected in 0L..revision) { "PLAN_REVISION_CONFLICT" }
        val stale = expected < revision
        val recoverySteps = owned?.steps.orEmpty().filter { owned?.progress?.get(it.id)?.recoveryVerification == true }
        val steps = if (stale) {
            owned?.steps.orEmpty() +
                incomingSteps.filter { incoming -> owned?.steps?.none { it.id == incoming.id } != false }
        } else incomingSteps
        val safeSteps = steps.filterNot { step -> recoverySteps.any { it.id == step.id } } + recoverySteps
        require(safeSteps.size in 1..40) { "CHECKLIST_SIZE_INVALID" }
        val inlineProgress = WorkflowPlanJsonCodec.parseInlineStepProgress(rawSteps, incomingSteps)
        val preserved = owned?.progress.orEmpty().filterKeys { id -> safeSteps.any { it.id == id } }
        val mergedProgress = preserved + inlineProgress.filterKeys { id ->
            preserved[id]?.recoveryVerification != true && (!stale || id !in preserved)
        }.mapValues { (id, value) ->
            if (value.state == PlanStepState.DONE && preserved[id]?.state == PlanStepState.DONE) {
                value.copy(evidenceRef = preserved[id]?.evidenceRef)
            } else value
        }
        val isReviewOnly = mode == RunMode.PLAN && (review || args.optBoolean("review_only"))
        return PlanDocument(
            planId = old?.planId ?: PlanId("plan-${UUID.randomUUID()}"),
            goalId = goalId,
            revision = (old?.revision ?: 0L) + 1,
            steps = safeSteps,
            executionRunId = runId,
            reviewOnly = isReviewOnly,
            progress = mergedProgress,
            proposal = proposal ?: old?.proposal,
            originalRequest = request ?: old?.originalRequest,
        ).also(::validate)
    }

    private fun progress(plan: PlanDocument, args: JSONObject, receipt: (String, String) -> String?): PlanDocument {
        val requestedId = args.optString("step_id").trim()
        val step = plan.steps.firstOrNull { it.id == requestedId }
            ?: plan.steps.firstOrNull { it.title.equals(requestedId, ignoreCase = true) }
            ?: error("CHECKLIST_STEP_UNKNOWN")
        val previous = plan.progress[step.id]
        val status = args.optString("status").trim().lowercase()
        val detail = args.optString("detail").trim().take(1000)
        val stale = args.has("expected_revision") && args.optLong("expected_revision") != plan.revision
        if (stale && previous?.state == PlanStepState.DONE && status != "done") return plan
        if (previous?.recoveryVerification == true && status == "pending") return plan
        val update = when (status) {
            "pending" -> PlanStepProgress(PlanStepState.PENDING, detail)
            "running" -> {
                val clearRecovery = previous?.recoveryVerification == true &&
                    args.optBoolean("verified_not_applied", false)
                val verified = clearRecovery && receipt(args.optString("evidence_call_id"), step.id) != null
                PlanStepProgress(
                    PlanStepState.RUNNING,
                    detail,
                    recoveryVerification = previous?.recoveryVerification == true && !verified,
                )
            }
            "done" -> {
                val ref = receipt(args.optString("evidence_call_id"), step.id)
                if (previous?.recoveryVerification == true && ref == null) return plan
                PlanStepProgress(PlanStepState.DONE, detail.ifBlank { previous?.detail.orEmpty() }, ref)
            }
            "blocked" -> PlanStepProgress(
                PlanStepState.BLOCKED,
                detail.ifBlank { "当前步骤受阻" },
                recoveryVerification = previous?.recoveryVerification == true,
            )
            else -> error("CHECKLIST_STATUS_INVALID")
        }
        return update(plan, step.id, update)
    }

    private fun update(plan: PlanDocument, step: String, progress: PlanStepProgress): PlanDocument {
        if (plan.progress[step] == progress) return plan
        val next = plan.copy(
            revision = plan.revision + 1,
            reviewOnly = false,
            progress = plan.progress + (step to progress),
        )
        validate(next)
        return next
    }

    private fun validate(plan: PlanDocument) {
        for (step in plan.steps) {
            val progress = plan.progress[step.id] ?: continue
            if (progress.state != PlanStepState.RUNNING && progress.state != PlanStepState.DONE) continue
            check(step.dependsOn.all { plan.progress[it]?.state == PlanStepState.DONE }) { "CHECKLIST_STEP_NOT_READY" }
        }
    }
}
