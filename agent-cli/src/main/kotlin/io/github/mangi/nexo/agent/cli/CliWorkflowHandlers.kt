package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import org.json.JSONArray
import org.json.JSONObject

class WorkflowCliBridgeHandler(
    private val runner: suspend (scope: String, tool: String, args: JSONObject) -> JSONObject,
) : CliBridgeHandler {
    override val namespace: String = "workflow"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("workflow", "status", "Inspect active plan and goal status for the current session scope", EffectClass.READ),
        CliBridgeCommand("workflow", "plan", "Read the current session plan steps and progress", EffectClass.READ),
        CliBridgeCommand("workflow", "goal", "Read the current session goal state, criteria, and budget", EffectClass.READ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        val scope = (request.args["scope"] ?: request.sessionKey ?: request.runId ?: "default").trim().ifBlank { "default" }
        return when (request.action) {
            "status" -> cliToolResult("WORKFLOW_STATUS_FAILED") {
                val plan = runner(scope, "plan_manage", JSONObject().put("action", "status"))
                if (plan.opt("ok") != true) return@cliToolResult plan
                val goal = runner(scope, "goal_manage", JSONObject().put("action", "status"))
                if (goal.opt("ok") != true) return@cliToolResult goal
                JSONObject()
                    .put("ok", true)
                    .put("scope", scope)
                    .put("plan", plan)
                    .put("goal", goal)
            }

            "plan" -> runWorkflow(scope, "plan_manage", JSONObject().put("action", "status"), "WORKFLOW_PLAN_FAILED")
            "goal" -> runWorkflow(scope, "goal_manage", JSONObject().put("action", "status"), "WORKFLOW_GOAL_FAILED")
            else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported workflow action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
        }
    }

    private suspend fun runWorkflow(scope: String, tool: String, args: JSONObject, errorCode: String): CliBridgeResponse =
        cliToolResult(errorCode) { runner(scope, tool, args) }
}

class ScheduleCliBridgeHandler(
    private val lister: suspend (activeOnly: Boolean) -> JSONArray,
) : CliBridgeHandler {
    override val namespace: String = "schedule"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("schedule", "list", "List scheduled automation tasks configured in Nexo", EffectClass.READ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        if (request.action != "list") {
            return CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported schedule action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
        }
        val activeOnly = request.args["active_only"].equals("true", ignoreCase = true) ||
            request.args["active-only"].equals("true", ignoreCase = true)
        return cliResult {
            val rows = lister(activeOnly)
            CliBridgeResponse.ok(JSONObject().put("count", rows.length()).put("schedules", rows).toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("SCHEDULE_LIST_FAILED", err.message ?: "Schedule repository unavailable")
        }
    }
}
