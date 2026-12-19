package io.github.zhh_lgtm.nexo.run

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ThreadContextElement

/** A consumer can observe cancellation and bind resources, but cannot cancel the owner. */
interface RunCancellationHandle {
    fun throwIfCancelled()
    fun registerCancel(cancel: () -> Unit): AutoCloseable
}

/** Transport code must propagate cancellation or a request for local input to the host. */
interface RunStopSignal

/** One per-invocation context for both suspend calls and synchronous transport callbacks. */
abstract class RunExecutionScope : AbstractCoroutineContextElement(Key), ThreadContextElement<RunExecutionScope?> {
    /** Observes the nested invocation only. Routing through the controller here would recurse. */
    open val invocationCancellation: RunCancellationHandle? get() = null

    /** Read-only binding from the active run. Unbound callers cannot claim artifact ownership. */
    open val executionIdentity: io.github.zhh_lgtm.nexo.kernel.api.RunRequest? get() = null

    open val isOnDeviceOnly: Boolean get() = false
    open fun onDeviceProcessingRequired(stop: () -> Unit): AutoCloseable? = null
    abstract fun registerCancel(cancel: () -> Unit): AutoCloseable?
    abstract fun throwIfCancelled()
    open fun throwIfStopped() = throwIfCancelled()
    abstract fun recordDeviceExecution(channel: DeviceExecutionChannel, stage: DeviceExecutionStage)

    final override fun updateThreadContext(context: CoroutineContext): RunExecutionScope? {
        val previous = active.get()
        active.set(this)
        return previous
    }

    final override fun restoreThreadContext(context: CoroutineContext, oldState: RunExecutionScope?) {
        if (oldState == null) active.remove() else active.set(oldState)
    }

    fun <T> withSyncScope(action: () -> T): T {
        val previous = updateThreadContext(this)
        return try {
            action()
        } finally {
            restoreThreadContext(this, previous)
        }
    }

    companion object Key : CoroutineContext.Key<RunExecutionScope> {
        private val active = ThreadLocal<RunExecutionScope?>()

        fun current(): RunExecutionScope? = active.get()
    }
}
