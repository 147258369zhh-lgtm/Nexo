package io.github.zhh_lgtm.nexo.run.workflow

import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.GoalCompletionNote
import io.github.zhh_lgtm.nexo.kernel.api.GoalSpec
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.NotepadRevision
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.PlanId
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepProgress
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.kernel.api.SessionId
import org.json.JSONArray
import org.json.JSONObject

/** JSON fields persisted in workflow-state and immutable revision documents. */
object WorkflowDocumentCodec {
    fun goalJson(goal: GoalSpec): JSONObject = JSONObject()
        .put("goal_id", goal.goalId.value)
        .put("session_id", goal.sessionId.value)
        .put("project_id", goal.projectId)
        .put("objective", goal.objective)
        .put("constraints", JSONArray(goal.constraints))
        .put("completion_criteria", JSONArray(goal.completionCriteria))
        .put("completion", goal.completionNote?.let { note -> JSONObject()
            .put("core_criteria_verified", note.coreCriteriaVerified)
            .put("missing_noncritical_items", JSONArray(note.missingNoncriticalItems))
            .put("impact", note.impact)
            .put("evidence", JSONArray(note.evidence)) })
        .put("plan_id", goal.planId?.value)
        .put("execution_run_id", goal.executionRunId)
        .put("revision", goal.revision)
        .put("state", goal.state.name)
        .put("budget", JSONObject()
            .put("soft_rounds", goal.budget.softRounds)
            .put("hard_rounds", goal.budget.hardRounds)
            .put("soft_duration_ms", goal.budget.softDurationMs)
            .put("hard_duration_ms", goal.budget.hardDurationMs)
            .put("soft_tool_calls", goal.budget.softToolCalls)
            .put("hard_tool_calls", goal.budget.hardToolCalls)
            .put("cost_limit_micros", goal.budget.costLimitMicros).put("cost_currency", goal.budget.costCurrency))

    fun parseGoal(json: JSONObject): GoalSpec = GoalSpec(
        goalId = GoalId(json.getString("goal_id")),
        sessionId = SessionId(json.getString("session_id")),
        projectId = json.optString("project_id").takeIf(String::isNotBlank),
        objective = json.optString("objective"),
        constraints = json.optJSONArray("constraints").stringList(),
        completionCriteria = json.optJSONArray("completion_criteria").stringList(),
        completionNote = json.optJSONObject("completion")?.let { note ->
            GoalCompletionNote(
                coreCriteriaVerified = note.optBoolean("core_criteria_verified", false),
                missingNoncriticalItems = note.optJSONArray("missing_noncritical_items").stringList(),
                impact = note.optString("impact"),
                evidence = note.optJSONArray("evidence").stringList(),
            )
        },
        planId = json.optString("plan_id").takeIf(String::isNotBlank)?.let(::PlanId),
        revision = json.optLong("revision", 0),
        executionRunId = json.opt("execution_run_id") as? String,
        state = GoalState.valueOf(json.optString("state", GoalState.DRAFT.name)),
        budget = json.optJSONObject("budget")?.let { budget ->
            RunBudget(
                budget.optNullableInt("soft_rounds"),
                budget.optNullableInt("hard_rounds"),
                budget.optNullableLong("soft_duration_ms"),
                budget.optNullableLong("hard_duration_ms"),
                budget.optNullableInt("soft_tool_calls"),
                budget.optNullableInt("hard_tool_calls"),
                budget.optNullableLong("cost_limit_micros"),
                budget.optString("cost_currency", "USD"),
            )
        } ?: RunBudget(),
    )

    fun planJson(plan: PlanDocument): JSONObject = JSONObject()
        .put("plan_id", plan.planId.value)
        .put("goal_id", plan.goalId?.value)
        .put("revision", plan.revision)
        .put("execution_run_id", plan.executionRunId)
        .put("review_only", plan.reviewOnly)
        .put("proposal", plan.proposal)
        .put("original_request", plan.originalRequest)
        .put("progress", JSONObject().also { out -> plan.progress.forEach { (id, value) ->
            out.put(id, JSONObject().put("state", value.state.name).put("detail", value.detail).put("evidence_ref", value.evidenceRef).put("recovery_verification", value.recoveryVerification))
        } })
        .put("steps", JSONArray().also { array ->
            plan.steps.forEach { step ->
                array.put(JSONObject()
                    .put("id", step.id)
                    .put("title", step.title)
                    .put("description", step.description)
                    .put("depends_on", JSONArray(step.dependsOn.toList()))
                    .put("required_capabilities", JSONArray(step.requiredCapabilities.toList()))
                    .put("effect", step.effectClass.name)
                    .put("estimated_cost", step.estimatedCost)
                    .put("verification", step.verification)
                    .put("reversible", step.reversible))
            }
        })

    fun parsePlan(json: JSONObject): PlanDocument = PlanDocument(
        planId = PlanId(json.getString("plan_id")),
        goalId = json.optString("goal_id").takeIf(String::isNotBlank)?.let(::GoalId),
        revision = json.optLong("revision"),
        steps = WorkflowPlanJsonCodec.parsePlanSteps(json.getJSONArray("steps")),
        executionRunId = json.optString("execution_run_id").takeIf(String::isNotBlank),
        reviewOnly = json.optBoolean("review_only"),
        proposal = json.opt("proposal") as? String,
        originalRequest = json.opt("original_request") as? String,
        progress = json.optJSONObject("progress")?.let { data -> data.keys().asSequence().associateWith { id ->
            val item = data.getJSONObject(id)
            PlanStepProgress(PlanStepState.valueOf(item.getString("state")), item.optString("detail"),
                item.optString("evidence_ref").takeIf(String::isNotBlank), item.optBoolean("recovery_verification"))
        } }.orEmpty(),
    )

    fun notepadJson(revision: NotepadRevision?): JSONObject = if (revision == null) JSONObject()
        .put("revision", 0).put("content", "").put("author", "").put("created_at", 0L)
    else JSONObject()
        .put("revision", revision.revision)
        .put("content", revision.content)
        .put("author", revision.author)
        .put("created_at", revision.createdAt)

    fun parseNotepad(json: JSONObject): NotepadRevision = NotepadRevision(
        revision = json.optLong("revision"),
        content = json.optString("content"),
        author = json.optString("author"),
        createdAt = json.optLong("created_at"),
    )

    private fun JSONArray?.stringList(): List<String> = buildList {
        if (this@stringList == null) return@buildList
        for (index in 0 until length()) optString(index).trim().takeIf(String::isNotBlank)?.let(::add)
    }

    private fun JSONObject.optNullableInt(name: String): Int? =
        if (!has(name) || isNull(name)) null else optInt(name)

    private fun JSONObject.optNullableLong(name: String): Long? =
        if (!has(name) || isNull(name)) null else optLong(name)
}
