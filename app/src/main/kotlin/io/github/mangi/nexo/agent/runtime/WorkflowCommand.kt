package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.application.api.WorkflowStateEngine
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import org.json.JSONObject

/** Only produced by the local conversation UI. No model-supplied text is parsed as a button. */
internal data class WorkflowCommand(
    val conversation: String,
    val mode: RunMode,
    val id: String,
    val revision: Long,
    val planId: String?,
    val planRevision: Long?,
    val state: String,
) {
    init {
        require(mode == RunMode.GOAL || mode == RunMode.PLAN)
        require(conversation.isNotBlank() && id.isNotBlank() && revision >= 0L)
    }
    fun matches(snapshot: WorkflowSnapshot): Boolean = from(snapshot, mode) == this

    fun json(): JSONObject = JSONObject().put("conversation", conversation).put("mode", mode.name)
        .put("id", id).put("revision", revision).put("plan", planId)
        .put("planRevision", planRevision).put("state", state)

    companion object {
        fun from(snapshot: WorkflowSnapshot, mode: RunMode): WorkflowCommand? = when (mode) {
            RunMode.PLAN -> snapshot.checklist?.takeIf { plan ->
                plan.steps.any { plan.progress[it.id]?.state != PlanStepState.DONE }
            }?.let {
                WorkflowCommand(snapshot.scopeId, mode, it.planId.value, it.revision, null, null,
                    if (it.reviewOnly) "REVIEW" else "RESUME")
            }
            RunMode.GOAL -> snapshot.goal?.takeUnless { WorkflowStateEngine.isTerminal(it.state) }?.let {
                WorkflowCommand(snapshot.scopeId, mode, it.goalId.value, it.revision,
                    snapshot.plan?.planId?.value, snapshot.plan?.revision, it.state.name)
            }
            else -> null
        }

        fun decode(json: JSONObject) = WorkflowCommand(
            json.getString("conversation"), RunMode.valueOf(json.getString("mode")),
            json.getString("id"), json.getLong("revision"), json.opt("plan") as? String,
            if (json.isNull("planRevision")) null else json.getLong("planRevision"), json.getString("state"),
        )
    }
}
