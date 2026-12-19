package io.github.zhh_lgtm.nexo.toolpermissions

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Version 1 uses an explicit null or a missing allowlist for the unrestricted default. */
object ToolBoundaryCodec {
    val denyAll = AgentToolPolicy(allowedTools = emptyList())

    fun decode(raw: String): AgentToolPolicy = try {
        val value = JSONObject(raw)
        require(value.get("version") == 1)
        val allowed = if (value.isNull("allowed")) null else patterns(value.getJSONArray("allowed"))
        AgentToolPolicy(allowed, patterns(value.getJSONArray("denied")))
    } catch (_: JSONException) {
        denyAll
    } catch (_: IllegalArgumentException) {
        denyAll
    }

    private fun patterns(array: JSONArray): List<String> = List(array.length()) { index ->
        val pattern = array.get(index)
        require(pattern is String && pattern.isNotBlank())
        pattern
    }

    fun encode(policy: AgentToolPolicy): String =
        JSONObject().put("version", 1)
            .put("allowed", policy.allowedTools?.let { JSONArray(it) } ?: JSONObject.NULL)
            .put("denied", JSONArray(policy.disallowedTools)).toString()
}
