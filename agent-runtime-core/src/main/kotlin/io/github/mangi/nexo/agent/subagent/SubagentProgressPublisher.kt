package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.runtime.AgentEvent
import java.util.concurrent.ConcurrentHashMap

class SubagentProgressPublisher(
    initial: SubagentActivitySnapshot,
    private val parentRound: Int,
    private val toolCallId: String,
    private val nanoTime: () -> Long,
    private val latestSnapshots: ConcurrentHashMap<String, String>,
    private val onProgress: (AgentEvent.SubagentProgress) -> Unit,
) {
    private val subagentId = initial.subagentId
    private val subagentType = initial.subagentType
    val tracker = with(initial) {
        SubagentStepTracker(
            subagentId, subagentType, description, prompt, model, provider, modelSource, reasoningEffort,
            reasoningSource, toolsSummary, maxToolCalls, fallbackReason, resumed,
        )
    }
    private var lastEmitNanos = 0L

    fun publishSnapshot(force: Boolean) {
        val now = nanoTime()
        if (!force && now - lastEmitNanos < PROGRESS_THROTTLE_NANOS) return
        lastEmitNanos = now
        val encoded = tracker.snapshot().encodeForWire()
        latestSnapshots[toolCallId] = encoded
        onProgress(
            AgentEvent.SubagentProgress(
                round = parentRound,
                toolCallId = toolCallId,
                subagentId = subagentId,
                subagentType = subagentType,
                snapshotJson = encoded,
            ),
        )
    }

    private companion object {
        const val PROGRESS_THROTTLE_NANOS = 80_000_000L
    }
}
