package io.github.mangi.nexo.agent.model

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

/**
 * Minimal cancellation and call-binding contract shared by `:agent-model` HTTP executors
 * and `:agent-gateway` streaming handlers without coupling to `:app`'s `AgentRunController`.
 */
interface ModelCallControl {
    val isCancelled: Boolean
    fun cancel()
    fun throwIfCancelled()
    fun registerCancel(cancel: () -> Unit): AutoCloseable
}

/** Lightweight standalone [ModelCallControl] for gateway requests and module unit tests. */
class SimpleModelCallControl(
    private val cancelMessage: String = "Model call cancelled",
) : ModelCallControl {
    private val cancelled = AtomicBoolean(false)
    private val callbacks = CopyOnWriteArrayList<() -> Unit>()

    override val isCancelled: Boolean
        get() = cancelled.get()

    override fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        callbacks.forEach { callback -> runCatching { callback() } }
        callbacks.clear()
    }

    override fun throwIfCancelled() {
        if (cancelled.get()) throw CancellationException(cancelMessage)
    }

    override fun registerCancel(cancel: () -> Unit): AutoCloseable {
        if (cancelled.get()) {
            runCatching(cancel)
            return AutoCloseable {}
        }
        callbacks.add(cancel)
        if (cancelled.get() && callbacks.remove(cancel)) {
            runCatching(cancel)
            return AutoCloseable {}
        }
        return AutoCloseable { callbacks.remove(cancel) }
    }
}
