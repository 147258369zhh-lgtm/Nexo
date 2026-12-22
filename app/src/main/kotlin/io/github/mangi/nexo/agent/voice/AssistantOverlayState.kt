package io.github.mangi.nexo.agent.voice

import io.github.mangi.nexo.application.conversation.AgentChatMessageUi

internal enum class NexoVoicePhase {
    READY,
    PROCESSING,
    ERROR,
}

internal data class NexoVoiceUiState(
    val messages: List<AgentChatMessageUi> = emptyList(),
    val phase: NexoVoicePhase = NexoVoicePhase.READY,
    val status: NexoVoiceStatus = NexoVoiceStatus.InputRequest,
)

internal sealed interface NexoVoiceStatus {
    data object InputRequest : NexoVoiceStatus
    data object Reasoning : NexoVoiceStatus
    data object Completed : NexoVoiceStatus
    data object ApprovalWaiting : NexoVoiceStatus
    data class RunningTool(val name: String) : NexoVoiceStatus
    data class Failed(val detail: String?) : NexoVoiceStatus
    data object Stopped : NexoVoiceStatus
}
