package io.github.mangi.nexo.agent.runtime

import android.os.Bundle
import android.os.SystemClock
import io.github.mangi.nexo.agent.workflow.GoalBudgetLimits
import io.github.mangi.nexo.agent.workflow.OwnerGoalEdit
import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget

/** Separate owner command, never exposed through the model tool dispatcher. */
object RuntimeGoalEditCommand {
    const val TIMEOUT_MS = 12_000L
    const val UNAVAILABLE = "GOAL_EDIT_UNAVAILABLE"
    const val BUSY = "GOAL_EDIT_STILL_RUNNING"
    const val REVIEW_REQUIRED = "GOAL_EDIT_EFFECT_REVIEW_REQUIRED"
    const val REQUEST_ID = "goal_edit_request_id"
    const val ERROR = "goal_edit_error"

    data class Request(val conversationId: String, val expectedRunId: String?, val edit: OwnerGoalEdit, val deadline: Long) {
        fun remainingMs(): Long = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
    }

    fun encode(scope: String, expectedRunId: String?, edit: OwnerGoalEdit, id: String): Bundle = Bundle().apply {
        putString(REQUEST_ID, id)
        putString("scope", scope); putString("expected_run", expectedRunId)
        putString("goal", edit.goalId.value); putLong("revision", edit.revision)
        putString("objective", edit.objective); putStringArrayList("criteria", ArrayList(edit.criteria))
        putInt("rounds", edit.budget.rounds); putInt("tools", edit.budget.toolCalls); putInt("minutes", edit.budget.minutes)
        putLong("deadline", SystemClock.elapsedRealtime() + TIMEOUT_MS)
        putBundle("before", Bundle().apply {
            val budget = edit.originalBudget
            budget.softRounds?.let { putInt("sr", it) }; budget.hardRounds?.let { putInt("hr", it) }
            budget.softToolCalls?.let { putInt("st", it) }; budget.hardToolCalls?.let { putInt("ht", it) }
            budget.softDurationMs?.let { putLong("sd", it) }; budget.hardDurationMs?.let { putLong("hd", it) }
            budget.costLimitMicros?.let { putLong("cost", it) }; putString("currency", budget.costCurrency)
        })
    }

    fun decode(data: Bundle): Request {
        val scope = requireNotNull(data.getString("scope")).also { require(it.isNotBlank() && it.length <= 256) }
        val runId = data.getString("expected_run")?.also { require(it.isNotBlank() && it.length <= 256) }
        val deadline = data.getLong("deadline")
        val criteria = requireNotNull(data.getStringArrayList("criteria"))
        val prior = requireNotNull(data.getBundle("before"))
        fun int(key: String) = prior.getInt(key).takeIf { prior.containsKey(key) }
        fun long(key: String) = prior.getLong(key).takeIf { prior.containsKey(key) }
        val budget = RunBudget(int("sr"), int("hr"), long("sd"), long("hd"), int("st"), int("ht"), long("cost"),
            requireNotNull(prior.getString("currency")))
        val edit = OwnerGoalEdit(GoalId(requireNotNull(data.getString("goal"))), data.getLong("revision"), budget,
            requireNotNull(data.getString("objective")), criteria,
            GoalBudgetLimits(data.getInt("rounds"), data.getInt("tools"), data.getInt("minutes")))
        return Request(scope, runId, edit, deadline).also { check(it.remainingMs() in 1..TIMEOUT_MS) { BUSY } }
    }

    fun failureMessage(code: String?): String = when (code) {
        BUSY, REVIEW_REQUIRED, "GOAL_EDIT_CONFLICT", "GOAL_EDIT_INVALID" -> code
        "GOAL_BUDGET_INVALID" -> "GOAL_EDIT_INVALID"
        "GOAL_NOT_FOUND" -> "GOAL_EDIT_CONFLICT"
        else -> UNAVAILABLE
    }
}
