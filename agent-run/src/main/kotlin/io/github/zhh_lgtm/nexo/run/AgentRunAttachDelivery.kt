package io.github.zhh_lgtm.nexo.run

/** Orders a run's replay history, live events, attach response, and terminal result. */
class AgentRunAttachDelivery<Event, Result>(
    private val onReplay: ((List<Event>) -> Unit)? = null,
    private val onEvent: (Event) -> Unit,
    private val onAttachResponse: (Boolean) -> Unit,
    private val onResult: (Result) -> Unit,
    private val onProjectionFailure: (Exception) -> Unit = {},
) {
    private enum class State {
        REPLAYING,
        LIVE,
        CLOSED,
    }

    private var state = State.REPLAYING
    private val replayEvents = mutableListOf<Event>()

    fun event(event: Event) {
        when (state) {
            State.REPLAYING -> replayEvents += event
            State.LIVE -> deliverSafely { onEvent(event) }
            State.CLOSED -> Unit
        }
    }

    fun attachResponse(attached: Boolean) {
        if (state != State.REPLAYING) return
        if (attached) {
            state = State.LIVE
            deliverReplay()
        } else {
            state = State.CLOSED
            replayEvents.clear()
        }
        onAttachResponse(attached)
    }

    fun result(result: Result) {
        if (beginResult()) onResult(result)
    }

    /** Closes delivery in the caller's event order and flushes history before completion. */
    fun beginResult(): Boolean {
        if (state == State.CLOSED) return false
        val needsReplay = state == State.REPLAYING
        state = State.CLOSED
        if (needsReplay) deliverReplay()
        return true
    }

    private fun deliverReplay() {
        val events = replayEvents.toList()
        replayEvents.clear()
        if (onReplay != null) {
            deliverSafely { onReplay(events) }
        } else {
            events.forEach { event -> deliverSafely { onEvent(event) } }
        }
    }

    private inline fun deliverSafely(deliver: () -> Unit) {
        try {
            deliver()
        } catch (failure: Exception) {
            runCatching { onProjectionFailure(failure) }
        }
    }
}
