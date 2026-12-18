package io.github.zhh_lgtm.nexo.run.workflow

import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepProgress
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState

/** Recover only local progress; never replay a tool or infer success from a cancelled run. */
object WorkflowStepRecovery {
    fun waiting(plan: PlanDocument): Boolean =
        plan.progress.values.any { it.state == PlanStepState.BLOCKED } && plan.steps.none { step ->
            plan.progress[step.id]?.state !in setOf(PlanStepState.DONE, PlanStepState.BLOCKED) &&
                step.dependsOn.all { plan.progress[it]?.state == PlanStepState.DONE }
        }

    fun requiredReceipts(plan: PlanDocument?): Set<String> = plan?.steps.orEmpty().mapNotNull { step ->
        val progress = plan?.progress?.get(step.id)?.takeIf { it.state == PlanStepState.DONE }
        if (progress != null && step.effectClass != EffectClass.READ) {
            check(!progress.evidenceRef.isNullOrBlank()) { "GOAL_EDIT_EFFECT_REVIEW_REQUIRED" }
        }
        progress?.evidenceRef
    }.toSet()

    fun adopt(plan: PlanDocument, runId: String, legacyGoalMayHaveExecuted: Boolean): PlanDocument {
        if (plan.executionRunId == runId && !plan.reviewOnly) return plan
        val progress = plan.progress.toMutableMap()
        for (step in plan.steps) {
            val previous = progress[step.id]
            val interrupted = previous?.state in setOf(PlanStepState.RUNNING, PlanStepState.BLOCKED)
            if (step.effectClass != EffectClass.READ && (interrupted || (legacyGoalMayHaveExecuted && previous == null))) {
                progress[step.id] = PlanStepProgress(
                    PlanStepState.BLOCKED,
                    "上次可能已执行；本轮只核对实际结果，不重复操作",
                    recoveryVerification = true,
                )
            } else if (previous?.state == PlanStepState.RUNNING) {
                progress.remove(step.id) // An interrupted read can be scheduled again.
            }
        }
        return plan.copy(executionRunId = runId, revision = plan.revision + 1, reviewOnly = false, progress = progress)
    }

    /** The answer is trusted input, not a receipt for a write earlier in the interrupted step. */
    fun resumeInput(plan: PlanDocument, runId: String): PlanDocument {
        val running = plan.steps.firstOrNull { plan.progress[it.id]?.state == PlanStepState.RUNNING }
        val progress = if (running == null || running.effectClass == EffectClass.READ) plan.progress else
            plan.progress + (running.id to plan.progress.getValue(running.id).copy(recoveryVerification = true))
        // Keep reviewOnly, dependencies, completed evidence and pending steps unchanged.
        return plan.copy(executionRunId = runId, revision = plan.revision + 1, progress = progress)
    }

    fun blocked(previous: PlanStepProgress?, effect: EffectClass, detail: String): PlanStepProgress =
        PlanStepProgress(
            PlanStepState.BLOCKED,
            detail,
            recoveryVerification = previous?.recoveryVerification == true ||
                (previous?.state == PlanStepState.RUNNING && effect != EffectClass.READ),
        )
}
