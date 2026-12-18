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
        SignedToolContext.hasPendingResponse(messages) -> preceding ?: initial
        purpose.allowsTools -> refresh()
        else -> JSONArray()
    }
    return selectLocalChatTools(filterPublished(candidates), messages, selectLocal, purpose.allowsTools)
}
