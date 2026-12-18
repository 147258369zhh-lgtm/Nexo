package io.github.mangi.nexo.agent.model

import org.json.JSONObject

/** A verified, non-secret file observation used to distinguish progress from repeated reads. */
data class FileProgressEvidence(
    val argumentsDigest: String,
    val path: String,
    val revision: String,
)

object ModelFileProgressEvidence {
    fun fromToolResult(call: AgentToolProtocol.ToolCall, result: AgentToolProtocol.ToolResult): FileProgressEvidence? {
        if (call.name != "stat_file") return null
        val receipt = runCatching { JSONObject(result.content) }.getOrNull() ?: return null
        if (receipt.opt("ok") != true) return null
        val file = receipt.optJSONObject("file") ?: return null
        val path = file.optString("path")
        val revision = file.optString("revision")
        val arguments = io.github.mangi.nexo.agent.capability.A2AToolCallIdentity.canonicalArgumentsDigest(call.argumentsJson)
        if (path.isBlank() || revision.isBlank() || arguments.isBlank()) return null
        return FileProgressEvidence(arguments, path, revision)
    }
}
