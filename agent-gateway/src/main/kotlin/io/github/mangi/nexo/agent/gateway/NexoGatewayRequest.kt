package io.github.mangi.nexo.agent.gateway

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.model.ProviderRequestPurpose
import io.github.mangi.nexo.data.model.CustomBody
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject

class NexoGatewayRequest(
    private val configuration: suspend (GatewayModelRoute) -> ModelConfig,
) {
    suspend fun build(body: JSONObject, route: GatewayModelRoute): ProviderRequest {
        val tools = body.optJSONArray("tools") ?: JSONArray()
        if (body.has("tools") && body.opt("tools") != JSONObject.NULL && body.optJSONArray("tools") == null) {
            throw GatewayRequestException(400, "invalid_request_error", "tools must be an array")
        }
        if (tools.length() > 256) throw GatewayRequestException(400, "invalid_request_error", "tools exceeds the 256 item limit")
        if (tools.length() > 0 && !route.supportsTools) {
            throw GatewayRequestException(400, "unsupported_capability", "The selected model does not have tools enabled")
        }
        if (body.has("n") && body.opt("n") != 1) {
            throw GatewayRequestException(400, "invalid_request_error", "Only one completion is supported")
        }
        val base = configuration(route)
        val overrides = JSONObject()
        FIELDS.forEach { key ->
            val value = body.opt(key)
            if (value != null && value != JSONObject.NULL && !(key == "temperature" && route.supportsTemperature == false)) {
                overrides.put(key, value)
            }
        }
        val config = if (overrides.length() == 0) base else {
            if (route.rejectsGenerationOverrides) {
                throw GatewayRequestException(400, "unsupported_parameter", "This Magpie route does not accept generation overrides")
            }
            val extra = JSONObject(base.extraBodyJson.ifBlank { "{}" })
            overrides.keys().forEach { extra.put(it, overrides.get(it)) }
            val custom = base.customBody.filterNot { overrides.has(it.key) } + overrides.keys().asSequence().map { key ->
                CustomBody(key, Json.parseToJsonElement((JSONObject.wrap(overrides.get(key)) ?: JSONObject.NULL).toString()))
            }.toList()
            base.copy(extraBodyJson = extra.toString(), customBody = custom)
        }
        return ProviderRequest(
            config = config,
            messages = body.getJSONArray("messages"),
            tools = tools,
            purpose = ProviderRequestPurpose.CHAT,
            // This ceiling is applied by every provider, including local runtimes and Magpie.
            budgetOutputTokenCeiling = body.optInt("_nexo_gateway_max_tokens", 0).takeIf { it > 0 },
        )
    }

    private companion object {
        val FIELDS = setOf(
            "temperature", "top_p", "top_k", "stop", "stop_sequences", "presence_penalty", "frequency_penalty",
            "seed", "logit_bias", "tool_choice", "parallel_tool_calls", "response_format", "reasoning_effort",
        )
    }
}

class GatewayRequestException(val status: Int, val type: String, message: String) : Exception(message)

enum class GatewayProtocol { CHAT, RESPONSES, MESSAGES }
