package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject

/** Reorder only the wire copy. Signed calls and their results must precede any intervening steering. */
internal class GeminiToolTurns(source: JSONArray, vertex: Boolean) {
    val messages = JSONArray()
    val start: Int

    init {
        val marked = (0 until source.length()).firstOrNull {
            source.optJSONObject(it)?.let(GeminiEphemeralState::isRunStart) == true
        }
        val firstLive = marked ?: (0 until source.length()).firstOrNull { index ->
            val message = source.optJSONObject(index) ?: return@firstOrNull false
            message.optString("role") == "assistant" && native(message, vertex) != null
        } ?: source.length()
        start = marked ?: (firstLive - 1 downTo 0).firstOrNull {
            val message = source.optJSONObject(it) ?: return@firstOrNull false
            message.optString("role") == "user" && !message.optBoolean("_nexo_observation") &&
                !message.optBoolean("_nexo_prompt_injection")
        } ?: firstLive

        var index = 0
        while (index < source.length()) {
            val message = source.optJSONObject(index)
            val parts = if (index >= start && message?.optString("role") == "assistant") native(message, vertex) else null
            if (message == null || parts == null) {
                messages.put(source.opt(index++))
                continue
            }
            val ids = callIds(message, parts, vertex)
            if (ids.isEmpty()) {
                messages.put(message)
                index++
                continue
            }
            val expected = ids.toSet()
            val results = mutableMapOf<String, JSONObject>()
            val deferred = mutableListOf<Any>()
            var valid = expected.size == ids.size && ids.none(String::isBlank)
            var end = index + 1
            while (end < source.length()) {
                val item = source.optJSONObject(end)
                if (item?.optString("role") == "assistant" || (item != null && GeminiEphemeralState.isRunStart(item))) break
                if (item != null && item.optString("role") == "tool" && item.optString("tool_call_id") in expected) {
                    if (results.put(item.getString("tool_call_id"), item) != null) valid = false
                } else deferred += source.get(end)
                end++
            }
            if (valid && results.size == ids.size) {
                messages.put(message)
                ids.forEach { messages.put(results.getValue(it)) }
                deferred.forEach { messages.put(it) }
            } else {
                // Keep incomplete or ambiguous batches as ordinary labeled history, without inventing results.
                messages.put(GeminiEphemeralState.withoutState(message))
                for (i in index + 1 until end) messages.put(source.get(i))
            }
            index = end
        }
    }

    private fun native(message: JSONObject, vertex: Boolean): JSONArray? =
        if (vertex) GeminiEphemeralState.vertexParts(message) else GeminiEphemeralState.steps(message)

    private fun callIds(message: JSONObject, parts: JSONArray, vertex: Boolean): List<String> = buildList {
        val mapped = message.optJSONArray("tool_calls")
        for (index in 0 until parts.length()) {
            val part = parts.optJSONObject(index) ?: continue
            if (vertex && part.has("functionCall")) add(mapped?.optJSONObject(size)?.optString("id").orEmpty())
            if (!vertex && part.optString("type") == "function_call") add(part.optString("id"))
        }
    }
}
