package io.github.mangi.nexo.fork.meeting
import io.github.mangi.nexo.agent.runtime.AgentArtifactReferenceCodec

import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference

import io.github.mangi.nexo.agent.model.AgentSensitiveToolPolicy
import io.github.mangi.nexo.agent.model.ModelToolTraceFormatter
import io.github.mangi.nexo.agent.runtime.AgentEvent
import java.security.MessageDigest
import org.json.JSONObject

enum class MeetingToolPhase(val wireValue: String) {
    RUNNING("running"), SUCCESS("success"), FAILED("failed"), UNKNOWN("unknown"), INTERRUPTED("interrupted");
    val terminal: Boolean get() = this != RUNNING
}

/** A small, readable trace, never a raw tool result or an image payload. */
data class MeetingToolActivity(
    val runId: String,
    val round: Int,
    val callId: String,
    val hosted: Boolean,
    val name: String,
    val phase: MeetingToolPhase,
    val arguments: String = "",
    val command: String? = null,
    val result: String? = null,
    val imageCount: Int = 0,
    val artifactId: String? = null,
    val artifactName: String? = null,
    val artifacts: List<RunArtifactReference> = emptyList(),
) {
    val messageId: String = idFor(runId, round, callId, hosted)
    val eventType: String get() = "$EVENT_PREFIX$messageId"

    fun durable(): MeetingToolActivity {
        val formatter = ModelToolTraceFormatter()
        val sensitive = AgentSensitiveToolPolicy.isSensitive(name)
        return copy(
            name = formatter.durableDisplayPreview(name, 160),
            arguments = if (sensitive) "" else formatter.durableDisplayPreview(arguments, 2_000),
            // Subagent commands are nested progress JSON; that belongs to the live Runtime, not this archive.
            command = command?.takeUnless { sensitive || name == "subagent" }
                ?.let { formatter.durableDisplayPreview(it, 4_000) },
            result = result?.takeUnless { sensitive }?.let { formatter.durableDisplayPreview(it, 4_000) },
            imageCount = imageCount.coerceAtLeast(0),
        )
    }

    fun encode(isHost: Boolean): String = JSONObject()
        .put("version", 1).put("run_id", runId).put("round", round).put("call_id", callId)
        .put("hosted", hosted).put("name", name).put("phase", phase.wireValue)
        .put("arguments", arguments).put("command", command ?: JSONObject.NULL)
        .put("result", result ?: JSONObject.NULL).put("image_count", imageCount).put("is_host", isHost)
        .put("artifact_id", artifactId).put("artifact_name", artifactName)
        .put("artifacts", AgentArtifactReferenceCodec.encode(artifacts))
        .toString()

    companion object {
        const val EVENT_PREFIX = "tool_activity:"

        fun idFor(runId: String, round: Int, callId: String, hosted: Boolean): String {
            // Length-delimited input prevents collisions in names and IDs supplied by providers.
            val key = "${runId.length}:$runId:$round:$hosted:${callId.length}:$callId"
            val bytes = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
            val digits = "0123456789abcdef"
            val hash = CharArray(bytes.size * 2) { index ->
                val byte = bytes[index / 2].toInt() and 255
                digits[if (index % 2 == 0) byte ushr 4 else byte and 15]
            }.concatToString()
            return "meeting-tool-$hash"
        }

        fun decode(payload: String): MeetingToolActivity? = runCatching {
            val json = JSONObject(payload)
            require(json.getInt("version") == 1)
            val phase = MeetingToolPhase.entries.first { it.wireValue == json.getString("phase") }
            MeetingToolActivity(
                runId = json.getString("run_id").also { require(it.isNotBlank()) },
                round = json.getInt("round").also { require(it >= 0) },
                callId = json.getString("call_id").also { require(it.isNotBlank()) },
                hosted = json.getBoolean("hosted"), name = json.getString("name"), phase = phase,
                arguments = json.optString("arguments"),
                command = if (json.isNull("command")) null else json.getString("command"),
                result = if (json.isNull("result")) null else json.getString("result"),
                imageCount = json.optInt("image_count").coerceAtLeast(0),
                artifactId = json.optString("artifact_id").takeIf { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,255}")) },
                artifactName = json.optString("artifact_name").takeIf(String::isNotBlank)?.take(255),
                artifacts = AgentArtifactReferenceCodec.decode(json.optJSONArray("artifacts")),
            )
        }.getOrNull()

        fun fromEvent(runId: String, event: AgentEvent, previous: MeetingToolActivity?): MeetingToolActivity? = when (event) {
            is AgentEvent.ToolStarted -> MeetingToolActivity(runId, event.round, event.toolCallId, false,
                event.name, MeetingToolPhase.RUNNING, event.argsPreview, event.command)
            is AgentEvent.ToolFinished -> MeetingToolActivity(runId, event.round, event.toolCallId, false,
                event.name, when (event.success) {
                    true -> MeetingToolPhase.SUCCESS
                    false -> MeetingToolPhase.FAILED
                    null -> if (event.resultSummary.contains("ok=false", ignoreCase = true)) MeetingToolPhase.FAILED else MeetingToolPhase.UNKNOWN
                }, arguments = previous?.arguments.orEmpty(), command = event.command ?: previous?.command,
                result = event.resultSummary, imageCount = event.imageCount, artifactId = event.artifactId, artifactName = event.artifactName,
                artifacts = event.artifacts)
            is AgentEvent.HostedToolStarted -> MeetingToolActivity(runId, event.round, event.toolCallId, true,
                event.name, MeetingToolPhase.RUNNING)
            is AgentEvent.HostedToolFinished -> MeetingToolActivity(runId, event.round, event.toolCallId, true,
                event.name, if (event.success) MeetingToolPhase.SUCCESS else MeetingToolPhase.FAILED)
            else -> null
        }
    }
}
