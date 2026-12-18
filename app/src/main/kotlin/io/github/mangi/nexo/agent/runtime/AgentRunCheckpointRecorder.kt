package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.ConversationMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** 将高频文本增量合并后按顺序异步写入单事实源 [RunJournal]，零 `runBlocking`。 */
internal class AgentRunCheckpointRecorder private constructor(
    context: Context,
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

    private val appContext = context.applicationContext ?: context
    private val lock = Any()
    private val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<Op>(Channel.UNLIMITED)
    private var nextSortIndex = 0
    private var pendingDelta: AgentEvent.AssistantBlockDelta? = null
    private var lastFlushNanos = nanoTime()
    private var closed = false

    init {
        writerScope.launch {
            val journal = RunJournal.get(appContext)
            for (op in queue) {
                when (op) {
                    is Op.Append -> runCatching { journal.appendInFlightEvent(runId, op.sortIndex, op.event, op.now) }
                    is Op.SaveContext -> runCatching { journal.saveInFlightContext(runId, op.snapshot) }
                    is Op.SaveTranscript -> runCatching { journal.saveInFlightTranscript(runId, op.transcript) }
                    is Op.Flush -> op.done.complete(Unit)
                    is Op.Discard -> {
                        runCatching { journal.removeInFlight(runId) }
                        op.done.complete(Unit)
                    }
                }
            }
        }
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

    /** 等待当前已入队的检查点写入落盘，不关闭记录器。 */
    suspend fun flush() {
        val barrier = CompletableDeferred<Unit>()
        synchronized(lock) {
            if (closed) return
            queue.trySend(Op.Flush(barrier))
        }
        runCatching { barrier.await() }
    }

    /** 把最后一段增量提交到日志并等待写入队列排空；日志由结果 ACK 或中断恢复负责删除。 */
    suspend fun seal() {
        val barrier = CompletableDeferred<Unit>()
        synchronized(lock) {
            if (closed) return
            flushPendingDeltaLocked()
            closed = true
            queue.trySend(Op.Flush(barrier))
            queue.close()
        }
        runCatching { barrier.await() }
        writerScope.cancel()
    }

    suspend fun discard() {
        val barrier = CompletableDeferred<Unit>()
        synchronized(lock) {
            pendingDelta = null
            if (closed) {
                writerScope.cancel()
                return
            }
            closed = true
            queue.trySend(Op.Discard(barrier))
            queue.close()
        }
        runCatching { barrier.await() }
        writerScope.cancel()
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

        suspend fun create(
            context: Context,
            request: AgentRuntimeWire.RunRequest,
            nanoTime: () -> Long = System::nanoTime,
        ): AgentRunCheckpointRecorder? {
            if (!AgentRunCheckpointStore.start(context, request)) return null
            return AgentRunCheckpointRecorder(
                context = context,
                runId = request.runId,
                nanoTime = nanoTime,
            )
        }
    }
}
