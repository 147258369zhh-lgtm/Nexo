package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Per-run wire aliases. Authorization, sensitivity, scheduling and persisted history use native IDs. */
internal class DomainToolProjection {
    private val families = mapOf(
        "device_info" to setOf("device_status", "network_info", "get_device_environment", "get_current_location"),
        "personal_search" to setOf(
            "search_contacts", "search_call_history", "search_messages", "search_audio", "search_recordings",
            "search_downloads", "search_coloros_recordings", "search_recording_summaries", "search_saved_places",
            "search_personal_orders", "search_qq_chat_images", "search_wechat_chat_images", "search_clipboard_history",
        ),
    )
    private val frozen = mutableMapOf<String, Set<String>>()

    class Wire(val request: ProviderRequest, private val aliases: Map<String, Set<String>>) {
        fun decode(response: ProviderResponse): ProviderResponse {
            val calls = response.assistantMessage.optJSONArray("tool_calls") ?: return response
            for (index in 0 until calls.length()) {
                val function = calls.optJSONObject(index)?.optJSONObject("function") ?: continue
                val allowed = aliases[function.optString("name")] ?: continue
                val arguments = try {
                    JSONObject(function.optString("arguments"))
                } catch (_: JSONException) {
                    continue
                }
                val action = arguments.remove("action") as? String ?: continue
                if (action !in allowed) continue
                function.put("name", action).put("arguments", arguments.toString())
            }
            // The provider's native signed blocks are kept untouched for the following turn.
            return response
        }
    }

    @Synchronized
    fun project(request: ProviderRequest): Wire {
        // Embedded models receive positional text schemas during prompt projection.
        if (!request.purpose.allowsTools || request.tools.length() == 0 ||
            request.effectiveConfig.isEmbeddedLocalTextModel()
        ) return Wire(request, emptyMap())
        val tools = request.effectiveTools
        val byName = (0 until tools.length()).map { tools.getJSONObject(it).getJSONObject("function") }
            .associateBy { it.getString("name") }
        val aliases = linkedMapOf<String, Set<String>>()
        for ((alias, family) in families) {
            if (alias in byName) continue
            // Freeze membership on first publication so later activations only append to the wire.
            val initial = frozen.getOrPut(alias) { byName.keys.intersect(family) }
            val members = initial.intersect(byName.keys)
            if (members.size < 2) continue
            val schemas = members.map { byName.getValue(it).getJSONObject("parameters") }
            if (schemas.any { it.toString() != schemas.first().toString() || it.has("required") }) continue
            aliases[alias] = members
        }
        if (aliases.isEmpty()) return Wire(request, emptyMap())
        val result = JSONArray()
        for (i in 0 until tools.length()) {
            val source = tools.getJSONObject(i)
            val id = source.getJSONObject("function").getString("name")
            val group = aliases.entries.firstOrNull { id in it.value }
            if (group == null) {
                result.put(source)
            } else if (id == group.value.first()) {
                val schema = JSONObject(byName.getValue(id).getJSONObject("parameters").toString())
                schema.getJSONObject("properties").put("action", JSONObject().put("type", "string")
                    .put("enum", JSONArray(group.value.toList())))
                schema.put("required", JSONArray().put("action"))
                val description = group.value.joinToString("\n") {
                    it + " " + byName.getValue(it).optString("description")
                }
                result.put(AgentToolSchema.function(group.key, description, schema))
            }
        }
        return Wire(request.copy(tools = result), aliases)
    }
}
