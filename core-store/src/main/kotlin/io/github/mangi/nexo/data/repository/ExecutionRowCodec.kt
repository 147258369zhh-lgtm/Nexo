package io.github.mangi.nexo.data.repository

import android.database.Cursor
import io.github.zhh_lgtm.nexo.application.api.*
import io.github.zhh_lgtm.nexo.kernel.api.*
import org.json.JSONObject

internal fun readRun(row: Cursor) = ExecutionRunSnapshot(
    decodeRunRequest(row.text("request_json")!!), RunState.valueOf(row.text("state")!!), row.number("last_sequence"),
    row.getColumnIndexOrThrow("checkpoint_sequence").let { if (row.isNull(it)) null else row.getLong(it) },
    row.number("created_at"), row.number("updated_at"),
    decodeRunRequest(row.text("admitted_request_json") ?: row.text("request_json")!!),
)

internal fun readFact(row: Cursor) = ExecutionFact(
    row.text("fact_key")!!, RunEventType.valueOf(row.text("type")!!), row.number("created_at"),
    row.text("turn_id")?.let(::TurnId), row.text("item_id")?.let(::ItemId),
    row.text("state")?.let(RunState::valueOf), row.text("tool_name"),
    row.getColumnIndexOrThrow("success").let { if (row.isNull(it)) null else row.getInt(it) == 1 }, row.text("error_code"),
    row.text("payload_ref"),
    row.text("budget_json")?.let { decodeBudget(JSONObject(it)) }, row.text("goal_id")?.let(::GoalId),
)

internal fun readCommit(row: Cursor, request: RunRequest): ExecutionCommit {
    val fact = readFact(row)
    return ExecutionCommit(row.text("event_id")!!, executionEvent(request, row.number("sequence"), fact), fact)
}

internal fun executionEvent(request: RunRequest, sequence: Long, fact: ExecutionFact) = ExecutionEvent(
    request.runId, sequence, fact.type, request.source, request.hostId, fact.createdAt,
    turnId = fact.turnId, itemId = fact.itemId, state = fact.state, errorCode = fact.errorCode, payloadRef = fact.payloadRef,
    budgetLimit = fact.budgetLimit, goalId = fact.goalId,
)

internal fun Cursor.text(name: String): String? = getColumnIndexOrThrow(name).let { if (isNull(it)) null else getString(it) }
internal fun Cursor.number(name: String): Long = getLong(getColumnIndexOrThrow(name))
internal fun encodeRunRequest(request: RunRequest): String = JSONObject().apply {
    put("run_id", request.runId.value); put("source", request.source.name); put("mode", request.mode.name)
    put("host_id", request.hostId.value); put("session_id", request.sessionId?.value)
    put("project_id", request.projectId); put("parent_run_id", request.parentRunId?.value)
    put("task_id", request.taskId?.value); put("goal_id", request.goalId?.value)
    put("budget", encodeBudget(request.budget))
}.toString()

internal fun decodeRunRequest(raw: String): RunRequest {
    val json = JSONObject(raw); val b = json.getJSONObject("budget")
    fun optional(name: String) = json.optString(name).takeIf(String::isNotEmpty)
    return RunRequest(
        RunId(json.getString("run_id")), RunSource.valueOf(json.getString("source")),
        RunMode.valueOf(json.getString("mode")), HostId(json.getString("host_id")),
        optional("session_id")?.let(::SessionId), optional("project_id"), optional("parent_run_id")?.let(::RunId),
        optional("task_id")?.let(::TaskId), optional("goal_id")?.let(::GoalId), decodeBudget(b),
    )
}

internal fun encodeBudget(budget: RunBudget) = JSONObject().apply {
    put("soft_rounds", budget.softRounds); put("hard_rounds", budget.hardRounds)
    put("soft_ms", budget.softDurationMs); put("hard_ms", budget.hardDurationMs)
    put("soft_tools", budget.softToolCalls); put("hard_tools", budget.hardToolCalls)
    put("cost", budget.costLimitMicros); put("currency", budget.costCurrency)
}

internal fun decodeBudget(json: JSONObject): RunBudget {
    fun number(name: String): Long? = if (json.isNull(name)) null else json.getLong(name)
    return RunBudget(
        number("soft_rounds")?.toInt(), number("hard_rounds")?.toInt(), number("soft_ms"),
        number("hard_ms"), number("soft_tools")?.toInt(), number("hard_tools")?.toInt(), number("cost"),
        json.optString("currency", "USD"),
    )
}
