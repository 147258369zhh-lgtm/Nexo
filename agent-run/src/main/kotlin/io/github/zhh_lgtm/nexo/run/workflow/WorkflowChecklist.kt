package io.github.zhh_lgtm.nexo.run.workflow

import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.PlanId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import org.json.JSONObject
import java.util.UUID
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepProgress
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState

/** Tracks changes committed by this run. Unknown revisions cannot be merged after a restart. */
class WorkflowChecklist(private val runId: String) {
    private var revision = -1L
    private var base = -1L
    private val changes = mutableMapOf<String, Long>()

    fun committed(old: PlanDocument?, plan: PlanDocument, args: JSONObject, forget: (String) -> Unit) {
        val progress = args.optString("action").trim().lowercase() in setOf("progress", "update_step")
        val step = if (progress) plan.progress.keys.singleOrNull { old?.progress?.get(it) != plan.progress[it] } else null
        old?.steps?.forEach { previous ->
            val before = old.progress[previous.id]
            val after = plan.progress[previous.id]
            if (previous !in plan.steps || (before?.state != after?.state &&
                    after?.state in setOf(PlanStepState.PENDING, PlanStepState.RUNNING)) ||
                (before?.recoveryVerification == true && after?.recoveryVerification == false && after.state == PlanStepState.RUNNING)
            ) forget(previous.id)
        }

        if (step == null || revision + 1 != plan.revision) {
            changes.clear()
            base = plan.revision
        }
        revision = plan.revision
        if (step != null) changes[step] = revision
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
            "set" -> "replace"
            "update_step" -> "progress"
            else -> name
        }
        if (args.has("expected_revision")) {
            val step = if (action == "progress") old?.steps?.firstOrNull {
                it.id == args.optString("step_id").trim()
            }?.id else null
            checkRevision(old, args.getLong("expected_revision"), step)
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
        val steps = WorkflowPlanJsonCodec.parsePlanSteps(rawSteps)
        require(steps.size in 1..40) { "CHECKLIST_SIZE_INVALID" }
        val inlineProgress = WorkflowPlanJsonCodec.parseInlineStepProgress(rawSteps, steps)
        val preserved = owned?.progress.orEmpty().filterKeys { id ->
            steps.firstOrNull { it.id == id } == owned?.steps?.firstOrNull { it.id == id }
        }
        check(owned?.progress?.values?.none { it.recoveryVerification } != false) { "CHECKLIST_EVIDENCE_REQUIRED" }
        val mergedProgress = preserved + inlineProgress.mapValues { (id, value) ->
            if (value.state == PlanStepState.DONE && preserved[id]?.state == PlanStepState.DONE) {
                value.copy(evidenceRef = preserved[id]?.evidenceRef)
            } else value
        }
        val isReviewOnly = mode == RunMode.PLAN && (review || args.optBoolean("review_only"))
        return PlanDocument(
            planId = old?.planId ?: PlanId("plan-${UUID.randomUUID()}"),
            goalId = goalId,
            revision = (old?.revision ?: 0L) + 1,
            steps = steps,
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
        if (plan.progress.values.any { it.recoveryVerification }) {
            check(previous?.recoveryVerification == true && status != "pending") { "CHECKLIST_EVIDENCE_REQUIRED" }
        }
        val update = when (status) {
            "pending" -> PlanStepProgress(PlanStepState.PENDING, detail)
            "running" -> {
                val clearRecovery = previous?.recoveryVerification == true &&
                    args.optBoolean("verified_not_applied", false)
                if (clearRecovery) {
                    check(receipt(args.optString("evidence_call_id"), step.id) != null) {
                        "CHECKLIST_EVIDENCE_REQUIRED"
                    }
                }
                PlanStepProgress(
                    PlanStepState.RUNNING,
                    detail,
                    recoveryVerification = previous?.recoveryVerification == true && !clearRecovery,
                )
            }
            "done" -> {
                val ref = receipt(args.optString("evidence_call_id"), step.id)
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

    private fun checkRevision(plan: PlanDocument?, expected: Long, step: String?) {
        val latest = plan?.revision ?: 0L
        if (expected == latest) return
        check(step != null && revision == latest && expected in base until latest &&
            (changes[step] ?: base) <= expected) { "PLAN_REVISION_CONFLICT" }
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
            if (progress.state == PlanStepState.DONE && step.effectClass != EffectClass.READ) {
                check(!progress.evidenceRef.isNullOrBlank()) { "CHECKLIST_EVIDENCE_REQUIRED" }
            }
        }
    }
}
