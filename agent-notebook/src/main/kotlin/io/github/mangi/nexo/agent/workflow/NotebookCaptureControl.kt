package io.github.mangi.nexo.agent.workflow

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

enum class NotebookRecordingPhase { IDLE, STARTING, RECORDING, PAUSED, SAVING, SAVED, ERROR }
data class NotebookRecordingState(
    val phase: NotebookRecordingPhase = NotebookRecordingPhase.IDLE,
    val durationMs: Long = 0,
    val level: Float = 0f,
    val noteId: String? = null,
    val message: String? = null,
    val sessionId: String? = null,
) {
    val active get() = when (phase) {
        NotebookRecordingPhase.STARTING, NotebookRecordingPhase.RECORDING,
        NotebookRecordingPhase.PAUSED, NotebookRecordingPhase.SAVING -> true
        else -> false
    }
}

enum class NotebookCaptureCommand(val terminal: Boolean = false) {
    RECORD, PAUSE, FINISH(true), INTERRUPTED(true), DISCARD(true)
}

/** The first terminal action wins, including races between a notification and the recorder page. */
class NotebookCaptureControl {
    private val command = MutableStateFlow(NotebookCaptureCommand.RECORD)
    val current get() = command.value
    fun request(next: NotebookCaptureCommand) { command.update { if (it.terminal) it else next } }
    suspend fun awaitResumeOrFinish() { command.first { it != NotebookCaptureCommand.PAUSE } }
}
