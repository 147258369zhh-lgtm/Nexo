package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.ConversationMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

interface CheckpointWriter {
    suspend fun appendInFlightEvent(runId: String, sortIndex: Int, event: AgentEvent, now: Long = System.currentTimeMillis())
    suspend fun saveInFlightContext(runId: String, snapshot: AgentContextSnapshot)
    suspend fun saveInFlightTranscript(runId: String, transcript: List<ConversationMessage>)
    suspend fun removeInFlight(runId: String)
}

/** Single writer per run. A barrier acknowledges all preceding writes or reports the first failure. */
class AgentRunCheckpointRecorder(
    private val journal: CheckpointWriter,
    private val runId: String,
    private val nanoTime: () -> Long,
) {
    private sealed interface Op {
        data class Append(val sortIndex: Int, val event: AgentEvent, val now: Long) : Op
        data class SaveContext(val snapshot: AgentContextSnapshot) : Op
        data class SaveTranscript(val transcript: List<ConversationMessage>) : Op
        data class Flush(val done: CompletableDeferred<Unit>) : Op
        data class Discard(val done: CompletableDeferred<Unit>) : Op
    }

    private val lock = Any()
    private val finished = CompletableDeferred<Unit>()
    private val queue = Channel<Op>(Channel.UNLIMITED)
    private var nextSortIndex = 0
    private var pendingDelta: AgentEvent.AssistantBlockDelta? = null
    private var lastFlushNanos = nanoTime()
    private var closed = false

    init {
        val worker = CoroutineScope(Dispatchers.IO).launch {
            var failure: Exception? = null
            for (op in queue) {
                try {
                    when (op) {
                        is Op.Append -> journal.appendInFlightEvent(runId, op.sortIndex, op.event, op.now)
                        is Op.SaveContext -> journal.saveInFlightContext(runId, op.snapshot)
                        is Op.SaveTranscript -> journal.saveInFlightTranscript(runId, op.transcript)
                        is Op.Flush -> op.done.report(failure)
                        is Op.Discard -> {
                            journal.removeInFlight(runId)
                            op.done.complete(Unit)
                        }
                    }
                } catch (error: Exception) {
                    if (op is Op.Discard) op.done.completeExceptionally(error)
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    if (error is InterruptedException || error is io.github.zhh_lgtm.nexo.run.RunStopSignal) {
                        throw kotlinx.coroutines.CancellationException("Checkpoint writer interrupted", error)
                    }
                    if (failure == null) failure = error
                }
            }
        }
        worker.invokeOnCompletion { cause ->
            if (cause != null) {
                synchronized(lock) {
                    closed = true
                    queue.close(cause)
                }
                finished.completeExceptionally(cause)
                while (true) {
                    when (val pending = queue.tryReceive().getOrNull() ?: break) {
                        is Op.Flush -> pending.done.completeExceptionally(cause)
                        is Op.Discard -> pending.done.completeExceptionally(cause)
                        else -> Unit
                    }
                }
            }
        }
    }

    private fun CompletableDeferred<Unit>.report(failure: Throwable?) {
        if (failure == null) complete(Unit) else completeExceptionally(failure)
    }

    fun accept(event: AgentEvent) {
        val checkpointEvent = event.recoveryProjection() ?: return
        synchronized(lock) {
            if (closed) return
            if (checkpointEvent is AgentEvent.AssistantBlockDelta) {
                val pending = pendingDelta
                if (
                    pending != null &&
                    pending.round == checkpointEvent.round &&
                    pending.kind == checkpointEvent.kind &&
                    pending.index == checkpointEvent.index
                ) {
                    pendingDelta = pending.copy(
                        deltaChars = pending.deltaChars + checkpointEvent.deltaChars,
                        delta = pending.delta + checkpointEvent.delta,
                    )
                } else {
                    flushPendingDeltaLocked()
                    pendingDelta = checkpointEvent
                }
                val elapsed = nanoTime() - lastFlushNanos
                if ((pendingDelta?.deltaChars ?: 0) >= MAX_BUFFERED_DELTA_CHARS || elapsed >= MAX_BUFFERED_DELTA_NANOS) {
                    flushPendingDeltaLocked()
                }
                return
            }
            flushPendingDeltaLocked()
            enqueueLocked(checkpointEvent)
        }
    }

    fun saveContext(snapshot: AgentContextSnapshot) {
        synchronized(lock) {
            if (closed) return
            flushPendingDeltaLocked()
            queue.trySend(Op.SaveContext(snapshot))
        }
    }

    fun saveTranscript(transcript: List<ConversationMessage>) {
        synchronized(lock) {
            if (closed) return
            flushPendingDeltaLocked()
            queue.trySend(Op.SaveTranscript(transcript))
        }
    }

    suspend fun flush() {
        val barrier = synchronized(lock) {
            if (closed) finished else {
                flushPendingDeltaLocked()
                CompletableDeferred<Unit>().also { queue.trySend(Op.Flush(it)).getOrThrow() }
            }
        }
        barrier.await()
    }

    suspend fun seal() = finish(discard = false)

    suspend fun discard() = finish(discard = true)

    private suspend fun finish(discard: Boolean) {
        synchronized(lock) {
            if (!closed) {
                if (discard) pendingDelta = null else flushPendingDeltaLocked()
                closed = true
                queue.trySend(if (discard) Op.Discard(finished) else Op.Flush(finished)).getOrThrow()
                queue.close()
            }
        }
        // Every terminal caller observes the same result. A cancelled waiter never cancels the writer.
        finished.await()
    }

    private fun flushPendingDeltaLocked() {
        val event = pendingDelta ?: return
        pendingDelta = null
        enqueueLocked(event)
        lastFlushNanos = nanoTime()
    }

    private fun enqueueLocked(event: AgentEvent) {
        queue.trySend(Op.Append(nextSortIndex++, event, System.currentTimeMillis()))
    }

    companion object {
        private const val MAX_BUFFERED_DELTA_CHARS = 512
        private const val MAX_BUFFERED_DELTA_NANOS = 250_000_000L
    }
}
