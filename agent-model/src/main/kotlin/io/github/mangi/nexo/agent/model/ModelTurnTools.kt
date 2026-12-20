package io.github.mangi.nexo.agent.model

import org.json.JSONArray

internal fun selectLocalChatTools(
    permitted: JSONArray,
    messages: JSONArray,
    selector: ((JSONArray, String) -> JSONArray)?,
    enabled: Boolean,
): JSONArray {
    if (!enabled || selector == null) return permitted
    val current = (messages.length() - 1 downTo 0).asSequence()
        .mapNotNull(messages::optJSONObject)
        .firstOrNull(AgentConversationCodec::isActualUserInput)
    return selector.invoke(permitted, current?.optString("content").orEmpty())
}

internal fun JSONArray.toolNames(): Set<String> =
    (0 until length()).mapNotNullTo(mutableSetOf()) { index ->
        optJSONObject(index)?.optJSONObject("function")?.optString("name")
    }

internal fun latestUserTextForRecovery(messages: JSONArray): String {
    for (index in messages.length() - 1 downTo 0) {
        val message = messages.optJSONObject(index) ?: continue
        if (message.optString("role") != "user" ||
            message.optBoolean(io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER)
        ) continue
        val content = message.opt("content")
        if (content is String && content.isNotBlank()) return content
    }
    return ""
}

/** A pending signed tool response must retain the catalogue used by the original call. */
internal fun turnTools(
    messages: JSONArray,
    purpose: ProviderRequestPurpose,
    initial: JSONArray,
    preceding: JSONArray?,
    refresh: () -> JSONArray,
    filterPublished: (JSONArray) -> JSONArray,
    selectLocal: ((JSONArray, String) -> JSONArray)?,
): JSONArray {
    val candidates = when {
        SignedToolContext.hasPendingResponse(messages) -> {
            val original = preceding ?: initial
            // Only extend a signed prefix after an explicit activation. Never rewrite an existing schema.
            if (needsToolRefresh(messages, purpose, original)) {
                val fresh = refresh()
                // A replacement must retire the old activation even in signed continuations.
                val current = fresh.toolNames()
                val known = original.toolNames()
                JSONArray().also { extended ->
                    for (i in 0 until original.length()) {
                        val schema = original.getJSONObject(i)
                        if (schema.getJSONObject("function").getString("name") in current) extended.put(schema)
                    }
                    for (i in 0 until fresh.length()) {
                        val schema = fresh.getJSONObject(i)
                        if (schema.getJSONObject("function").getString("name") !in known) extended.put(schema)
                    }
                }
            } else original
        }
        purpose.allowsTools -> refresh()
        else -> JSONArray()
    }
    val selected = selectLocalChatTools(filterPublished(candidates), messages, selectLocal, purpose.allowsTools)
    if (preceding == null || selectLocal == null) return selected
    val byName = (0 until selected.length()).map(selected::getJSONObject)
        .associateBy { it.getJSONObject("function").getString("name") }
    return JSONArray((preceding.toolNames() + byName.keys).mapNotNull(byName::get))
}

fun needsToolRefresh(messages: JSONArray, purpose: ProviderRequestPurpose, previous: JSONArray): Boolean =
    purpose.allowsTools && (!SignedToolContext.hasPendingResponse(messages) ||
        ("tool_activate" in previous.toolNames() && activatedInLastBatch(messages)))

private fun activatedInLastBatch(messages: JSONArray): Boolean {
    for (index in messages.length() - 1 downTo 0) {
        val message = messages.optJSONObject(index) ?: continue
        if (message.optString("role") != "assistant") continue
        val calls = message.optJSONArray("tool_calls") ?: return false
        return (0 until calls.length()).any {
            calls.optJSONObject(it)?.optJSONObject("function")?.optString("name") == "tool_activate"
        }
    }
    return false
}
