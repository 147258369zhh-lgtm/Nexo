package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import org.json.JSONObject

class ControlCliBridgeHandler(
    private val runner: suspend (args: JSONObject) -> JSONObject,
) : CliBridgeHandler {
    override val namespace: String = "control"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("control", "list", "List Nexo app control capabilities", EffectClass.READ),
        CliBridgeCommand("control", "search", "Search Nexo app control capabilities by keyword", EffectClass.READ),
        CliBridgeCommand("control", "get", "Read current state of a Nexo app control capability", EffectClass.READ),
        CliBridgeCommand("control", "audit", "Inspect recent Nexo app control audit entries", EffectClass.READ),
        CliBridgeCommand(
            namespace = "control",
            action = "execute",
            summary = "Execute a Nexo app control capability (governed by PolicyEngine and NexoAppControlRegistry)",
            effectClass = EffectClass.REVERSIBLE_WRITE,
            policyRisk = PolicyRisk.STANDARD_WRITE,
        ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        return when (request.action) {
            "list" -> {
                val args = JSONObject().put("action", "list")
                request.args["category"]?.takeIf(String::isNotBlank)?.let { args.put("category", it) }
                dispatch(args, "CONTROL_LIST_FAILED")
            }

            "search" -> {
                val query = (request.args["query"] ?: request.positional.joinToString(" ")).trim()
                if (query.isBlank()) {
                    return CliBridgeResponse.error("MISSING_QUERY", "Usage: nexo control search <query>")
                }
                dispatch(JSONObject().put("action", "search").put("query", query), "CONTROL_SEARCH_FAILED")
            }

            "get" -> {
                val id = (request.args["id"] ?: request.positional.firstOrNull().orEmpty()).trim()
                if (id.isBlank()) {
                    return CliBridgeResponse.error("MISSING_ID", "Usage: nexo control get <capability_id>")
                }
                dispatch(JSONObject().put("action", "get").put("id", id), "CONTROL_GET_FAILED")
            }

            "audit" -> {
                val limit = request.args["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50
                dispatch(JSONObject().put("action", "audit").put("limit", limit), "CONTROL_AUDIT_FAILED")
            }

            "execute" -> {
                val id = (request.args["id"] ?: request.positional.getOrNull(0).orEmpty()).trim()
                if (id.isBlank()) {
                    return CliBridgeResponse.error("MISSING_ID", "Usage: nexo control execute <capability_id> [--params '{\"k\":\"v\"}']")
                }
                val rawParams = request.args["params"] ?: request.args["parameters"] ?: request.positional.getOrNull(1) ?: "{}"
                val params = cliResult { JSONObject(rawParams) }.getOrElse {
                    return CliBridgeResponse.error("INVALID_PARAMS_JSON", "--params must be a valid JSON object")
                }
                dispatch(
                    JSONObject()
                        .put("action", "execute")
                        .put("id", id)
                        .put("parameters", params),
                    "CONTROL_EXECUTE_FAILED",
                )
            }

            else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported control action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
        }
    }

    private suspend fun dispatch(args: JSONObject, errorCode: String): CliBridgeResponse = cliResult {
        val payload = runner(args)
        CliDeviceResponse.toCliResponse(payload, errorCode)
    }.getOrElse {
        CliBridgeResponse.error(errorCode, "Control operation failed")
    }
}

class AutomationCliBridgeHandler(
    private val runner: suspend (args: JSONObject) -> JSONObject,
) : CliBridgeHandler {
    override val namespace: String = "automation"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("automation", "list", "List configured Nexo automations, schedules, and event triggers", EffectClass.READ),
        CliBridgeCommand("automation", "dry-run", "Dry-run an automation definition without executing side effects", EffectClass.READ),
        CliBridgeCommand("automation", "trace", "Inspect execution trace for an automation task or run ID", EffectClass.READ),
        CliBridgeCommand("automation", "enable", "Enable (resume) a configured automation task", EffectClass.REVERSIBLE_WRITE),
        CliBridgeCommand("automation", "disable", "Disable (pause) a configured automation task", EffectClass.REVERSIBLE_WRITE),
        CliBridgeCommand(
            namespace = "automation",
            action = "run",
            summary = "Manually trigger an enabled automation task immediately",
            effectClass = EffectClass.EXTERNAL_SIDE_EFFECT,
            policyRisk = PolicyRisk.HIGH_RISK_IRREVERSIBLE,
        ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        return when (request.action) {
            "list" -> {
                val args = JSONObject().put("action", "list")
                (request.args["id"] ?: request.positional.firstOrNull())?.trim()?.takeIf(String::isNotEmpty)?.let { args.put("id", it) }
                dispatch(args, "AUTOMATION_LIST_FAILED")
            }

            "dry-run" -> {
                val id = (request.args["id"] ?: request.positional.firstOrNull().orEmpty()).trim()
                if (id.isBlank()) {
                    return CliBridgeResponse.error("MISSING_ID", "Usage: nexo automation dry-run <task_id> [--payload '{}']")
                }
                val payload = request.args["payload"]?.let { raw ->
                    cliResult { JSONObject(raw) }.getOrElse {
                        return CliBridgeResponse.error("INVALID_PAYLOAD_JSON", "--payload must be a valid JSON object")
                    }
                }
                val args = JSONObject().put("action", "dry_run").put("id", id)
                payload?.let { args.put("triggerPayload", it) }
                dispatch(args, "AUTOMATION_DRY_RUN_FAILED")
            }

            "trace" -> {
                val idOrRun = (request.args["run_id"] ?: request.args["id"] ?: request.positional.firstOrNull().orEmpty()).trim()
                if (idOrRun.isBlank()) {
                    return CliBridgeResponse.error("MISSING_ID", "Usage: nexo automation trace <task_id_or_run_id>")
                }
                val args = JSONObject().put("action", "trace")
                if (request.args.containsKey("run_id")) args.put("runId", idOrRun) else args.put("id", idOrRun)
                dispatch(args, "AUTOMATION_TRACE_FAILED")
            }

            "enable", "disable", "run" -> {
                val id = (request.args["id"] ?: request.positional.firstOrNull().orEmpty()).trim()
                if (id.isBlank()) {
                    return CliBridgeResponse.error("MISSING_ID", "Usage: nexo automation ${request.action} <task_id>")
                }
                val mappedAction = when (request.action) {
                    "enable" -> "resume"
                    "disable" -> "pause"
                    else -> "run"
                }
                val args = JSONObject()
                    .put("action", mappedAction)
                    .put("id", id)
                    .put("confirmed", true)
                dispatch(args, "AUTOMATION_ACTION_FAILED")
            }

            else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported automation action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
        }
    }

    private suspend fun dispatch(args: JSONObject, errorCode: String): CliBridgeResponse = cliResult {
        val payload = runner(args)
        CliDeviceResponse.toCliResponse(payload, errorCode)
    }.getOrElse {
        CliBridgeResponse.error(errorCode, "Automation operation failed")
    }
}
