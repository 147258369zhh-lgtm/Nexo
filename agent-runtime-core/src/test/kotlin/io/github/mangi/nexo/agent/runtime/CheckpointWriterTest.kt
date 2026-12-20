package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.ConversationMessage
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class CheckpointWriterTest {
    private class Sink(private val write: suspend (AgentEvent) -> Unit) : CheckpointWriter {
        var discarded = false
        override suspend fun appendInFlightEvent(runId: String, sortIndex: Int, event: AgentEvent, now: Long) = write(event)
        override suspend fun saveInFlightContext(runId: String, snapshot: AgentContextSnapshot) = Unit
        override suspend fun saveInFlightTranscript(runId: String, transcript: List<ConversationMessage>) = Unit
        override suspend fun removeInFlight(runId: String) { discarded = true }
    }

    private val event = AgentEvent.AssistantBlockDelta(
        round = 1, kind = AgentEvent.AssistantBlockKind.TEXT, index = 0, deltaChars = 1, delta = "x",
    )

    @Test fun isolatedDeltaIsWrittenWithoutAnotherEventOrFlush() = runBlocking {
        val written = CompletableDeferred<AgentEvent>()
        val recorder = AgentRunCheckpointRecorder(Sink { written.complete(it) }, "run", this) { 0L }
        recorder.accept(event)
        assertEquals(event, withTimeout(5_000) { written.await() })
        recorder.seal()
    }

    @Test fun flushIncludesBufferedTextAndDoesNotCloseTheRecorder() = runBlocking {
        val events = mutableListOf<AgentEvent>()
        val recorder = AgentRunCheckpointRecorder(Sink { events.add(it) }, "run", this) { 0L }
        recorder.accept(event)
        recorder.flush()
        assertEquals(listOf(event), events)
        recorder.accept(event)
        recorder.seal()
        assertEquals(listOf(event, event), events)
    }

    @Test fun stoppedWriterFailsQueuedAndSubsequentBarriers() = runBlocking<Unit> {
        withTimeout(5_000) {
            for (stop in listOf(InterruptedException("interrupt"), kotlinx.coroutines.CancellationException("cancel"))) {
                val recorder = AgentRunCheckpointRecorder(Sink { throw stop }, "run", this) { 0L }
                recorder.accept(event)
                val failure = runCatching { recorder.flush() }.exceptionOrNull()
                assertTrue(failure is kotlinx.coroutines.CancellationException)
                if (stop is InterruptedException) assertTrue(generateSequence(failure) { it.cause }.any { it is InterruptedException })
                assertTrue(runCatching { recorder.seal() }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            }
        }
    }

    @Test fun diskFailureIsReportedByFlushAndSeal() = runBlocking<Unit> {
        val recorder = AgentRunCheckpointRecorder(Sink { throw IOException("disk full") }, "run", this) { 0L }
        recorder.accept(event)
        assertTrue(runCatching { recorder.flush() }.exceptionOrNull() is IOException)
        assertTrue(runCatching { recorder.seal() }.exceptionOrNull() is IOException)
    }

    @Test fun cancellingRunDoesNotCancelApplicationOwnedWriter() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val written = CompletableDeferred<Unit>()
        val recorder = AgentRunCheckpointRecorder(Sink {
            started.complete(Unit)
            release.await()
            written.complete(Unit)
        }, "run", this) { 0L }
        val run = async {
            recorder.accept(event)
            recorder.seal()
        }
        started.await()
        run.cancelAndJoin()
        release.complete(Unit)
        withTimeout(5_000) { written.await(); recorder.seal() }
    }

    @Test fun cancelledCloserDoesNotInterruptDrainOrReportSuccessToConcurrentDiscard() = runBlocking<Unit> {
        withTimeout(5_000) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val sink = Sink { started.complete(Unit); release.await() }
            val recorder = AgentRunCheckpointRecorder(sink, "run", this) { 0L }
            recorder.accept(event)
            val first = async(start = CoroutineStart.UNDISPATCHED) { recorder.seal() }
            started.await()
            first.cancelAndJoin()
            val second = async(start = CoroutineStart.UNDISPATCHED) { recorder.discard() }
            assertFalse(second.isCompleted)
            release.complete(Unit)
            second.await()
            assertFalse(sink.discarded)
        }
    }
}
