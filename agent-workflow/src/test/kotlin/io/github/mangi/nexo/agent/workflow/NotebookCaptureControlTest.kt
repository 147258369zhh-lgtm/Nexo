package io.github.mangi.nexo.agent.workflow

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class NotebookCaptureControlTest {
    @Test fun resumeAndFinishWakePausedRecordingAndLateCommandsCannotOverrideFinish() = runBlocking {
        val capture = NotebookCaptureControl()
        capture.request(NotebookCaptureCommand.PAUSE)
        val paused = async(start = CoroutineStart.UNDISPATCHED) { capture.awaitResumeOrFinish() }
        assertFalse(paused.isCompleted)
        capture.request(NotebookCaptureCommand.RECORD)
        withTimeout(1_000) { paused.await() }
        capture.request(NotebookCaptureCommand.PAUSE)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { capture.awaitResumeOrFinish() }
        capture.request(NotebookCaptureCommand.FINISH)
        withTimeout(1_000) { waiting.await() }
        capture.request(NotebookCaptureCommand.DISCARD)
        capture.request(NotebookCaptureCommand.RECORD)
        assertEquals(NotebookCaptureCommand.FINISH, capture.current)
    }
}
