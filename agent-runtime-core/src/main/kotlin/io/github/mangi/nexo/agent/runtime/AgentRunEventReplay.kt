package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference

enum class RecordedToolOutcome { SUCCESS, FAILED, UNKNOWN }

/** Legacy events may omit success. A summary alone never confirms a deliverable artifact. */
fun AgentEvent.ToolFinished.recordedOutcome(): RecordedToolOutcome = when {
    effectUnknown -> RecordedToolOutcome.UNKNOWN
    success == true -> RecordedToolOutcome.SUCCESS
    success == false -> RecordedToolOutcome.FAILED
    resultSummary.contains("ok=false", ignoreCase = true) -> RecordedToolOutcome.FAILED
    resultSummary.contains("未确认") || resultSummary.contains("待核对") -> RecordedToolOutcome.UNKNOWN
    else -> RecordedToolOutcome.SUCCESS
}

fun AgentEvent.ToolFinished.confirmedArtifacts(): List<RunArtifactReference> {
    if (success != true || effectUnknown) return emptyList()
    return artifacts.ifEmpty {
        artifactId?.let { listOf(RunArtifactReference(it, artifactName?.takeIf(String::isNotBlank) ?: "文件")) }.orEmpty()
    }
}

fun replayArtifactMessageIds(runId: String, events: List<AgentEvent>): Set<String> = buildSet {
    events.forEach { event ->
        val baseId: String
        val artifacts: List<RunArtifactReference>
        when (event) {
            is AgentEvent.ToolFinished -> {
                baseId = "artifact-$runId-${event.round}-${event.toolCallId}"
                artifacts = event.confirmedArtifacts()
            }
            is AgentEvent.AssistantReceived -> {
                baseId = "artifact-$runId-${event.round}-model"
                artifacts = event.artifacts
            }
            else -> return@forEach
        }
        artifacts.distinctBy { it.id }.forEachIndexed { index, artifact ->
            add(artifactMessageId(baseId, index, artifact.id))
        }
    }
}

class RunEventReplay<T>(val messages: List<T>, val updateTimestamp: Boolean)

/** The caller maps events to immutable lists. Returning the same list signals no visible change. */
fun <T> replayRunEvents(
    runId: String,
    events: List<AgentEvent>,
    initial: List<T>,
    project: (AgentEvent, List<T>) -> List<T>,
): RunEventReplay<T> {
    var messages = initial
    var updateTimestamp = false
    AgentRunEventCoalescer.replay(runId, events) { event ->
        val next = project(event, messages)
        if (next !== messages && event !is AgentEvent.AssistantBlockDelta && event !is AgentEvent.SubagentProgress) {
            updateTimestamp = true
        }
        messages = next
    }
    return RunEventReplay(messages, updateTimestamp)
}
