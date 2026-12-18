package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.kernel.api.GoalCompletionNote
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import org.json.JSONArray
import org.json.JSONObject

/** Shared pure parsing and authorization helpers for workflow tool mutations. */
object WorkflowToolMutationRules {
    val TERMINAL_GOAL_STATE_NAMES: Set<String> = setOf("COMPLETED", "FAILED", "CANCELLED")

    fun kind(tool: String): String = when (tool) {
        "goal_manage" -> "goal"
        "plan_manage" -> "plan"
        "notepad_manage" -> "notepad"
        else -> error("UNKNOWN_WORKFLOW_TOOL")
    }

    fun workflowPausedAllows(tool: String, action: String, arguments: JSONObject): Boolean = when (tool) {
        "goal_manage" -> when (action) {
            "status", "revision", "revise", "update", "pause", "cancel", "increase_budget" -> true
            "transition" -> arguments.optString("transition") in setOf("resume", "fail", "cancel")
            else -> false
        }
        "plan_manage" -> action in setOf("status", "revision", "set", "replace", "adopt")
        "notepad_manage" -> action in setOf("read", "revision")
        else -> false
    }

    fun parseCompletionNote(arguments: JSONObject): GoalCompletionNote {
        val completion = arguments.optJSONObject("completion")
            ?: error("GOAL_COMPLETION_NOTE_REQUIRED")
        return GoalCompletionNote(
            coreCriteriaVerified = completion.optBoolean("core_criteria_verified", false),
            missingNoncriticalItems = completion.optJSONArray("missing_noncritical_items").stringList(),
            impact = completion.optString("impact").take(4_000),
            evidence = completion.optJSONArray("evidence").stringList(),
        )
    }

    fun parseReceiptBudget(body: JSONObject): RunBudget = body.getJSONObject("budget").let { limits ->
        fun number(key: String): Long? = if (limits.isNull(key)) null else limits.getLong(key)
        RunBudget(
            softRounds = number("soft_rounds")?.toInt(),
            hardRounds = number("hard_rounds")?.toInt(),
            softDurationMs = number("soft_duration_ms"),
            hardDurationMs = number("hard_duration_ms"),
            softToolCalls = number("soft_tool_calls")?.toInt(),
            hardToolCalls = number("hard_tool_calls")?.toInt(),
            costLimitMicros = number("cost_limit_micros"),
            costCurrency = limits.optString("cost_currency", "USD"),
        )
    }

    fun parseBudgetIncreaseTarget(current: RunBudget, args: JSONObject): RunBudget {
        fun value(key: String, old: Long?, max: Long): Long? {
            if (!args.has(key)) return old
            val number = args.get(key) as? Number ?: error("INVALID_GOAL_BUDGET")
            val next = number.toLong()
            require(next in 1..max && number.toDouble() == next.toDouble()) { "INVALID_GOAL_BUDGET" }
            return next
        }
        require(!args.has("cost_currency") || args.getString("cost_currency") == current.costCurrency) {
            "COST_BUDGET_CURRENCY_MISMATCH"
        }
        return RunBudget(
            softRounds = value("soft_rounds", current.softRounds?.toLong(), 10_000)?.toInt(),
            hardRounds = value("hard_rounds", current.hardRounds?.toLong(), 10_000)?.toInt(),
            softDurationMs = value("soft_duration_ms", current.softDurationMs, Int.MAX_VALUE.toLong()),
            hardDurationMs = value("hard_duration_ms", current.hardDurationMs, Int.MAX_VALUE.toLong()),
            softToolCalls = value("soft_tool_calls", current.softToolCalls?.toLong(), 100_000)?.toInt(),
            hardToolCalls = value("hard_tool_calls", current.hardToolCalls?.toLong(), 100_000)?.toInt(),
            costLimitMicros = value("cost_limit_micros", current.costLimitMicros, Int.MAX_VALUE.toLong()),
            costCurrency = current.costCurrency,
        )
    }

    fun JSONArray?.stringList(): List<String> = buildList {
        if (this@stringList == null) return@buildList
        for (index in 0 until length()) optString(index).trim().takeIf(String::isNotBlank)?.let(::add)
    }
}
