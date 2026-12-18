package io.github.mangi.nexo.agent.model

import org.json.JSONArray

object AuxiliaryHistoryPrivacy {
    fun requiresDevice(history: List<ConversationMessage>): Boolean = history.any { message ->
        when {
            message.onDeviceOnly != null -> message.onDeviceOnly == true
            message.contextSummary -> true // Older summaries have no source locality.
            message.role != "user" -> false
            else -> legacyUserRequiresDevice(message)
        }
    }

    fun legacyUserRequiresDevice(message: ConversationMessage): Boolean =
        restrictedText(message.content) || message.contentJson.isNotBlank() && runCatching {
            val parts = JSONArray(message.contentJson)
            (0 until parts.length()).any { index ->
                val part = parts.optJSONObject(index)
                part?.optString("type") == "text" && restrictedText(part.optString("text"))
            }
        }.getOrDefault(true)

    private fun restrictedText(text: String) = text.isNotBlank() &&
        AgentModelLongMessagePromptOptimization.requiresLocalProcessing(AgentModelFileReferencePromptCodec.parse(text).request)
}
