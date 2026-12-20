package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import org.json.JSONArray
import org.json.JSONObject

class BusCliBridgeHandler(
    private val registrationsProvider: suspend () -> List<UnifiedCapabilityRegistration>,
    private val encodeList: (List<UnifiedCapabilityRegistration>) -> JSONArray,
    private val callExecutor: suspend (String, String, JSONObject, CliBridgeRequest) -> JSONObject,
) : CliBridgeHandler {
    override val namespace: String = "bus"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("bus", "list", "List all unified capability bus registrations (Mail, CloudDrive, OpenAPI, MCP, Connectors, Plugins)", EffectClass.READ),
        CliBridgeCommand(
            namespace = "bus",
            action = "call",
            summary = "Invoke a configured capability bus tool (Mail, CloudDrive, OpenAPI, MCP, Connector, Plugin) via PolicyEngine",
            effectClass = EffectClass.EXTERNAL_SIDE_EFFECT,
            policyRisk = PolicyRisk.EXTERNAL_EGRESS,
            dataSensitivity = DataSensitivity.NORMAL,
        ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "list" -> handleList(request)
        "call" -> handleCall(request)
        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported bus action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun handleList(request: CliBridgeRequest): CliBridgeResponse {
        val kindRaw = request.args["kind"]?.trim().orEmpty()
        val kindFilter = if (kindRaw.isNotEmpty()) {
            CapabilityBusKind.fromWireValue(kindRaw)
                ?: return CliBridgeResponse.error("INVALID_BUS_KIND", "Unknown capability bus kind: $kindRaw")
        } else null
        val readyOnly = request.args["ready_only"].equals("true", ignoreCase = true) ||
            request.args["ready-only"].equals("true", ignoreCase = true)
        val query = (request.args["query"] ?: request.positional.firstOrNull().orEmpty()).trim()
        return cliResult {
            val all = registrationsProvider()
            val filtered = all
                .filter { kindFilter == null || it.kind == kindFilter }
                .filter { !readyOnly || it.readyForDispatch }
                .filter { reg ->
                    query.isEmpty() ||
                        listOf(reg.registrationId, reg.displayName, reg.namespace, reg.kind.wireValue)
                            .any { it.contains(query, ignoreCase = true) } ||
                        reg.toolIds.any { it.contains(query, ignoreCase = true) }
                }
            val payload = JSONObject()
                .put("count", filtered.size)
                .put("registrations", encodeList(filtered))
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse {
            CliBridgeResponse.error("BUS_LIST_FAILED", "Failed to list capability bus")
        }
    }

    private suspend fun handleCall(request: CliBridgeRequest): CliBridgeResponse {
        val registrationId = (request.args["registration_id"] ?: request.args["id"] ?: request.positional.getOrNull(0)).orEmpty().trim()
        val toolName = (request.args["tool"] ?: request.positional.getOrNull(1)).orEmpty().trim()
        if (registrationId.isBlank() || toolName.isBlank()) {
            return CliBridgeResponse.error("MISSING_ARGUMENT", "Usage: nexo bus call <registration_id> <tool> [--args <json>]")
        }
        val rawArgs = request.args["args"] ?: request.positional.getOrNull(2) ?: "{}"
        val argsJson = cliResult { JSONObject(rawArgs) }.getOrElse {
            return CliBridgeResponse.error("INVALID_ARGS_JSON", "--args must be a valid JSON object")
        }
        return cliResult {
            val result = callExecutor(registrationId, toolName, argsJson, request)
            val ok = result.optBoolean("ok", true)
            if (ok) {
                CliBridgeResponse.ok(result.toString())
            } else {
                CliBridgeResponse.error(
                    result.optString("code").ifBlank { "BUS_CALL_FAILED" },
                    result.optString("message").ifBlank { "Capability bus tool call failed" },
                    payloadJson = result.toString(),
                )
            }
        }.getOrElse {
            CliBridgeResponse.error("BUS_CALL_FAILED", "Capability bus call failed")
        }
    }
}
