package io.github.zhh_lgtm.nexo.run

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Serializes a single run's checkpoint, live event delivery, reconnect replay, and terminal claim. */
class RunSession<Event : Any, Result : Any, Transcript : Any, ContextSnapshot : Any>(
    private val runId: String,
    initialTranscript: Transcript,
    private val resultRunId: (Result) -> String,
    private val projectForReplay: (Event) -> Event?,
    private val replacePreviousWithSameKey: (Event) -> Pair<Int, String>?,
    private val mergeAdjacent: (previous: Event, next: Event) -> Event?,
    private val isLiveOnly: (Event) -> Boolean,
    private val admitEvent: (Event) -> Boolean,
    private val observeEvent: (Event) -> Unit,
    private val recordEvent: (Event) -> Unit,
    private val recordCheckpoint: (Transcript, ContextSnapshot?) -> Unit,
    private val recordTerminal: (Result) -> Unit,
    private val terminalRecordFailure: (Result, Throwable) -> Result,
    private val beforeTerminalPublish: (Result) -> Unit,
    private val afterTerminalPublish: () -> Unit,
    initialEventSink: ((Event) -> Unit)? = null,
    initialResultSink: ((Result) -> Unit)? = null,
) {
    private enum class State { RUNNING, COMMITTING, TERMINAL }

    private data class Subscriber<Event, Result>(
        val eventSink: (Event) -> Unit,
        val resultSink: (Result) -> Unit,
    )

    private val lock = ReentrantLock()
    private var state = State.RUNNING
    @Volatile private var stateSnapshot = State.RUNNING
    private var latestTranscript = initialTranscript
    private var latestContext: ContextSnapshot? = null
    private val replayEvents = mutableListOf<Event>()
    private val subscribers = mutableListOf<Subscriber<Event, Result>>()

    init {
        if (initialEventSink != null || initialResultSink != null) {
            subscribers += Subscriber(initialEventSink ?: {}, initialResultSink ?: {})
        }
    }

    @Volatile var terminalResult: Result? = null
        private set

    @Volatile var isTerminalFlag: Boolean = false
        private set

    val transcript: Transcript get() = lock.withLock { latestTranscript }
    val contextSnapshot: ContextSnapshot? get() = lock.withLock { latestContext }
    val isTerminal: Boolean get() = isTerminalFlag
    val isCommitting: Boolean get() = stateSnapshot == State.COMMITTING

    private fun setStateLocked(next: State) {
        state = next
        stateSnapshot = next
        if (next == State.TERMINAL) isTerminalFlag = true
    }

    fun updateTranscript(transcript: Transcript) = lock.withLock {
        if (state == State.RUNNING) {
            recordCheckpoint(transcript, latestContext)
            latestTranscript = transcript
        }
    }

    fun updateContext(snapshot: ContextSnapshot) = lock.withLock {
        if (state == State.RUNNING) {
            recordCheckpoint(latestTranscript, snapshot)
            latestContext = snapshot
        }
    }

    fun beforeExecution(recordStart: () -> Unit) = lock.withLock {
        check(state == State.RUNNING) { "RUN_NOT_EXECUTABLE" }
        recordStart()
    }

    fun prepareInput(recordInput: () -> Unit) = lock.withLock {
        check(state == State.RUNNING)
        recordInput()
    }

    fun emit(event: Event): Boolean = lock.withLock {
        if (state != State.RUNNING) return false
        if (isLiveOnly(event)) {
            subscribers.forEach { it.eventSink(event) }
        } else {
            if (!admitEvent(event)) return false
            deliver(event)
        }
        true
    }

    /** Replay, acknowledgement, and registration share the live delivery lock. */
    fun attach(eventSink: (Event) -> Unit, resultSink: (Result) -> Unit, onReplayComplete: () -> Unit): Boolean = lock.withLock {
        if (state == State.TERMINAL) return false
        replayEvents.forEach(eventSink)
        onReplayComplete()
        subscribers += Subscriber(eventSink, resultSink)
        true
    }

    fun steer(admit: () -> Boolean): Boolean = lock.withLock { state == State.RUNNING && admit() }

    fun <T : Event> steer(existing: () -> T?, admit: () -> Boolean, createEvent: () -> T): T? = lock.withLock {
        existing()?.let { return it }
        if (state != State.RUNNING || !admit()) return null
        createEvent().also(::deliver)
    }

    private fun deliver(event: Event) {
        // A failed ledger write must never appear as a committed event on reconnect.
        recordEvent(event)
        observeEvent(event)
        projectForReplay(event)?.let(::appendReplay)
        subscribers.forEach { it.eventSink(event) }
    }

    private fun appendReplay(event: Event) {
        val key = replacePreviousWithSameKey(event)
        if (key != null) {
            val previousIndex = replayEvents.indexOfLast { replacePreviousWithSameKey(it) == key }
            if (previousIndex < 0) replayEvents += event else replayEvents[previousIndex] = event
            return
        }
        val merged = replayEvents.lastOrNull()?.let { mergeAdjacent(it, event) }
        if (merged == null) replayEvents += event else replayEvents[replayEvents.lastIndex] = merged
    }

    /** Claim completion before the ledger and outbox writes so cancellation cannot publish a competing outcome. */
    fun complete(
        result: Result,
        persistResult: (Result) -> Unit,
        finish: (Result) -> Unit,
        stopObserving: () -> Unit,
    ): Boolean {
        lock.withLock {
            if (state != State.RUNNING) return false
            require(resultRunId(result) == runId) { "Result runId does not match the active session" }
            setStateLocked(State.COMMITTING)
        }
        val published = recordedResult(result, stopObserving)
        val persistFailure = runCatching { persistResult(published) }.exceptionOrNull()
        settle(published, finish, stopObserving, persistFailure)
        return true
    }

    /** Coroutine-native completion supporting suspend outbox/checkpoint persistence outside the lock. */
    suspend fun completeSuspend(
        result: Result,
        persistResult: suspend (Result) -> Unit,
        finish: (Result) -> Unit,
        stopObserving: () -> Unit,
    ): Boolean {
        lock.withLock {
            if (state != State.RUNNING) return false
            require(resultRunId(result) == runId) { "Result runId does not match the active session" }
            setStateLocked(State.COMMITTING)
        }
        val published = recordedResult(result, stopObserving)
        val persistFailure = runCatching { persistResult(published) }.exceptionOrNull()
        settle(published, finish, stopObserving, persistFailure)
        return true
    }

    /**
     * Suspends the active in-memory session cleanly for durable `WAITING_FOR_APPROVAL` without
     * recording a terminal failure in the ledger. Subscribers receive the suspended result and
     * the execution coroutine exits with zero threads held.
     */
    suspend fun suspendForApproval(
        createResult: (Transcript, ContextSnapshot?) -> Result,
        recordSuspension: (Transcript, ContextSnapshot?) -> Unit,
        beforePublish: suspend (Result) -> Unit,
        stopObserving: () -> Unit,
    ): Boolean {
        // Claim the same transcript/context pair for the durable checkpoint and the reply.
        val (suspendedResult, transcript, context) = lock.withLock {
            if (state != State.RUNNING) return false
            val result = createResult(latestTranscript, latestContext)
            require(resultRunId(result) == runId)
            setStateLocked(State.COMMITTING)
            Triple(result, latestTranscript, latestContext)
        }
        val failure = runCatching { recordSuspension(transcript, context) }.exceptionOrNull()
        if (failure != null) {
            val failed = failureResult(suspendedResult, failure, stopObserving)
            runCatching { recordTerminal(failed) }.exceptionOrNull()?.let { if (it !== failure) failure.addSuppressed(it) }
            settle(failed, {}, stopObserving, failure)
        } else {
            // The ledger already owns the suspension. A failed auxiliary checkpoint must not erase it.
            val checkpointFailure = runCatching { beforePublish(suspendedResult) }.exceptionOrNull()
            settle(suspendedResult, {}, stopObserving, checkpointFailure)
        }
        return true
    }

    fun cancel(
        createResult: (Transcript, ContextSnapshot?) -> Result,
        stop: () -> Unit,
        finish: () -> Unit,
    ): Boolean {
        val result = lock.withLock {
            if (state != State.RUNNING) return false
            createResult(latestTranscript, latestContext).also {
                require(resultRunId(it) == runId)
                setStateLocked(State.COMMITTING)
            }
        }
        val stopped = runCatching(stop)
        val published = recordedResult(result) {}
        settle(published, { finish() }, {}, stopped.exceptionOrNull())
        return true
    }

    private fun recordedResult(result: Result, stopObserving: () -> Unit): Result =
        runCatching { recordTerminal(result) }.exceptionOrNull()?.let {
            failureResult(result, it, stopObserving)
        } ?: result

    private fun failureResult(result: Result, failure: Throwable, stopObserving: () -> Unit): Result =
        try {
            terminalRecordFailure(result, failure)
        } catch (mappingFailure: Throwable) {
            // Never send a successful result if even constructing the failure result was impossible.
            settle(null, {}, stopObserving, mappingFailure, cleanupResult = result)
            throw mappingFailure
        }

    private fun settle(result: Result?, finish: (Result) -> Unit, stopObserving: () -> Unit,
        failure: Throwable?, cleanupResult: Result = requireNotNull(result)) {
        val listeners = lock.withLock {
            terminalResult = result
            setStateLocked(State.TERMINAL)
            val pending = subscribers.toList()
            subscribers.clear()
            replayEvents.clear()
            pending
        }
        var first = failure
        fun deliver(block: () -> Unit) {
            try { block() } catch (error: Throwable) {
                if (first == null) first = error else if (first !== error) first?.addSuppressed(error)
            }
        }
        if (result != null) deliver { finish(result) }
        deliver(stopObserving)
        deliver { beforeTerminalPublish(cleanupResult) }
        if (result != null) listeners.forEach { subscriber -> deliver { subscriber.resultSink(result) } }
        deliver(afterTerminalPublish)
        first?.let { throw it }
    }
}
