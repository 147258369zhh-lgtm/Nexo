package io.github.mangi.nexo.fork.meeting

import io.github.mangi.nexo.agent.runtime.AgentEvent
import kotlinx.coroutines.channels.Channel

/** Coalesce adjacent text chunks while a slow database writer is suspended; never merge across a tool boundary. */
internal class MeetingRunEventMailbox {
    private val lock = Any()
    private val queue = ArrayDeque<Pending>()
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private var closed = false
    private val previewLimit = MeetingStreamActivity.MAX_PREVIEW_CHARS + 1
    // Bound arguments and replacements on the callback side, before a slow writer can
    // accumulate several references to large results. Redaction still happens on IO.
    private fun bounded(event: AgentEvent): AgentEvent = when (event) {
        is AgentEvent.AssistantBlockEnd -> event.copy(replacementContent = event.replacementContent?.take(previewLimit))
        is AgentEvent.AssistantReceived -> event.copy(reasoningContent = event.reasoningContent.take(previewLimit),
            toolNames = emptyList(), artifacts = event.artifacts.take(8))
        is AgentEvent.ToolStarted -> event.copy(argsPreview = event.argsPreview.take(8_192), command = event.command?.take(16_384))
        is AgentEvent.ToolFinished -> event.copy(resultSummary = event.resultSummary.take(16_384),
            command = event.command?.take(16_384), workflowReference = null, mediaTraceLabel = null)
        else -> event
    }
    private class Pending(source: AgentEvent) {
        val event = (source as? AgentEvent.AssistantBlockDelta)?.copy(delta = "") ?: source
        val text = (source as? AgentEvent.AssistantBlockDelta)?.let {
            StringBuilder(it.delta.take(MeetingStreamActivity.MAX_PREVIEW_CHARS + 1))
        }
        fun matches(delta: AgentEvent.AssistantBlockDelta): Boolean =
            (event as? AgentEvent.AssistantBlockDelta)?.let {
                it.round == delta.round && it.index == delta.index && it.kind == delta.kind
            } == true
        fun materialize(): AgentEvent = (event as? AgentEvent.AssistantBlockDelta)?.let {
            it.copy(delta = text.toString(), deltaChars = text!!.length)
        } ?: event
    }
    class Delivery(private val event: AgentEvent?) { fun getOrNull(): AgentEvent? = event }

    fun trySend(event: AgentEvent) = synchronized(lock) {
        if (closed) return@synchronized
        val last = queue.lastOrNull()
        if (event is AgentEvent.AssistantBlockDelta && last?.matches(event) == true) {
            val remaining = MeetingStreamActivity.MAX_PREVIEW_CHARS + 1 - last.text!!.length
            if (remaining > 0) last.text.append(event.delta.take(remaining))
        } else queue.addLast(Pending(bounded(event)))
        signal.trySend(Unit)
        Unit
    }

    suspend fun receiveCatching(): Delivery {
        while (true) {
            synchronized(lock) {
                if (queue.isNotEmpty()) return Delivery(queue.removeFirst().materialize())
                if (closed) return Delivery(null)
            }
            signal.receiveCatching()
        }
    }

    fun close() = synchronized(lock) { closed = true; signal.close(); Unit }

    fun release() = synchronized(lock) { closed = true; queue.clear(); signal.close(); Unit }
}
