package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import org.json.JSONObject

/** Bounded tool receipt metadata only; no prompts, raw JSON, URLs, keys or filenames in metrics. */
internal object MediaRunTrace {
    private val operations = setOf("image_generate", "image_edit", "image_status", "video_generate", "video_status",
        "video_understand", "music_generate", "speech_transcribe", "speech_synthesize")
    private val token = Regex("[A-Za-z0-9_][A-Za-z0-9_./:-]{0,95}")

    fun label(tool: String, result: AgentToolProtocol.ToolResult): String? {
        if (tool !in setOf("cloud_media", "voice_synthesize")) return null
        val receipt = runCatching { JSONObject(result.content) }.getOrNull() ?: return null
        val operation = if (tool == "voice_synthesize") "speech_synthesize" else receipt.optString("operation")
        if (operation !in operations) return null
        return buildList {
            add(operation)
            for ((field, prefix) in listOf("provider_id" to "account", "provider" to "provider", "model" to "model")) {
                receipt.optString(field).takeIf { token.matches(it) && !it.contains("://") }?.let { add("$prefix=$it") }
            }
            when {
                receipt.optBoolean("reused_request") -> add("reused")
                receipt.optBoolean("pending") -> add("pending")
                receipt.optBoolean("outcome_unknown") -> add("unconfirmed")
                receipt.optBoolean("ok") -> {
                    val count = result.artifacts.distinctBy { it.id }.size
                    if (count > 0) add("files=${count.coerceAtMost(100)}")
                }
            }
        }.joinToString(" · ").take(256)
    }
}
