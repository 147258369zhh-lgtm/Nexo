package io.github.mangi.nexo.ui.voice.assistant

import io.github.mangi.nexo.application.conversation.waitingForApproval
import io.github.mangi.nexo.agent.runtime.supplementMessageId
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.voice.AssistantOverlayProjection
import io.github.mangi.nexo.agent.voice.NexoVoicePhase
import io.github.mangi.nexo.agent.voice.NexoVoiceStatus
import io.github.mangi.nexo.agent.voice.NexoVoiceUiState
import io.github.mangi.nexo.application.conversation.AgentChatMessageUi
import io.github.mangi.nexo.application.conversation.SystemNoticeCode
import io.github.mangi.nexo.application.conversation.UserMessageUi
import io.github.mangi.nexo.agent.runtime.AgentRunEventCoalescer
import io.github.mangi.nexo.ui.app.AgentRunMessageProjector

internal class AssistantOverlayRunProjection : AssistantOverlayProjection {
    private val runMessageProjector = AgentRunMessageProjector()
    private val eventCoalescer = AgentRunEventCoalescer()

    override fun appendDelta(runId: String, event: AgentEvent.AssistantBlockDelta): AgentEvent.AssistantBlockDelta? =
        eventCoalescer.append(runId, event)

    override fun flushDelta(runId: String): AgentEvent.AssistantBlockDelta? = eventCoalescer.flush(runId)

    override fun applyEvent(
        runId: String,
        event: AgentEvent,
        state: NexoVoiceUiState,
    ): NexoVoiceUiState {
        var messages = runMessageProjector.applyEvent(runId, event, state.messages)
        var status = state.status
        var phase = state.phase
        when (event) {
            is AgentEvent.UserSupplementReceived -> {
                val id = supplementMessageId(runId, event.index)
                if (messages.none { it.id == id }) {
                    messages = messages + UserMessageUi(id = id, content = event.text)
                }
            }
            is AgentEvent.ToolStarted -> status = NexoVoiceStatus.RunningTool(event.name)
            is AgentEvent.HostedToolStarted -> status = NexoVoiceStatus.RunningTool(event.name)
            is AgentEvent.RunFailed -> {
                phase = NexoVoicePhase.ERROR
                status = NexoVoiceStatus.Failed(event.reason)
            }
            is AgentEvent.ContextCompaction,
            is AgentEvent.ModelRetryScheduled,
            is AgentEvent.ProviderRequestStarted,
            -> status = NexoVoiceStatus.Reasoning
            else -> Unit
        }
        return state.copy(messages = messages, phase = phase, status = status)
    }

    override fun finishRun(
        runId: String,
        result: AgentRuntimeWire.RunResult,
        previous: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        if (result.waitingForApproval) {
            val settled = runMessageProjector.finalizeRun(runId, previous)
            runMessageProjector.clearRun(runId)
            return AgentRunMessageProjector.applyApproval(runId, settled, result)
        }
        var messages = runMessageProjector.finalizeText(
            runId,
            runMessageProjector.finalizeThinking(runId, previous),
        )
        if (!result.ok) {
            messages = runMessageProjector.failRunningTools(
                result.error ?: SYNTHETIC_RUNTIME_FAILED,
                messages,
            )
        }
        val notice = when {
            result.ok && result.content.isBlank() -> SystemNoticeCode.EmptyResult
            !result.ok && result.error == LEGACY_STOPPED_ERROR -> SystemNoticeCode.Stopped
            !result.ok -> SystemNoticeCode.RuntimeFailed
            else -> null
        }
        messages = AgentRunMessageProjector.applyResult(
            runId, messages, result.content, notice,
            detail = result.error.takeIf { notice == SystemNoticeCode.RuntimeFailed },
        )
        runMessageProjector.clearRun(runId)
        return messages
    }

    override fun stopRun(runId: String, previous: List<AgentChatMessageUi>): List<AgentChatMessageUi> {
        val messages = runMessageProjector.failRunningTools(
            SYNTHETIC_STOPPED,
            runMessageProjector.finalizeText(runId, runMessageProjector.finalizeThinking(runId, previous)),
        )
        runMessageProjector.clearRun(runId)
        return messages
    }

    private companion object {
        const val LEGACY_STOPPED_ERROR = "已停止"
        const val SYNTHETIC_STOPPED = "nexo_status:stopped"
        const val SYNTHETIC_RUNTIME_FAILED = "nexo_status:runtime_failed"
    }
}
