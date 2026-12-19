package io.github.zhh_lgtm.nexo.run

import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Logger

/** Cancels one nested host invocation while its enclosing Run may continue. */
class RunResourceScope(private val cancelled: () -> RuntimeException) : AutoCloseable, RunCancellationHandle {
    override fun throwIfCancelled() = checkActive()
    override fun registerCancel(cancel: () -> Unit): AutoCloseable = register(cancel)

    private val registrations = linkedSetOf<Registration>()
    @Volatile private var closed = false

    val isClosed get() = closed

    fun checkActive() {
        if (closed) throw cancelled()
    }

    fun register(cancel: () -> Unit): AutoCloseable {
        val registration = Registration(cancel)
        val accepted = synchronized(registrations) {
            !closed && registrations.add(registration)
        }
        if (!accepted) registration.cancel()
        return registration
    }

    override fun close() {
        val pending = synchronized(registrations) {
            if (closed) return
            closed = true
            registrations.toList().also { registrations.clear() }
        }
        // A callback may unregister another resource or re-enter the scope.
        pending.forEach { it.cancel() }
    }

    private inner class Registration(action: () -> Unit) : AutoCloseable {
        private val callback = AtomicReference<(() -> Unit)?>(action)

        override fun close() {
            callback.set(null)
            synchronized(registrations) { registrations.remove(this) }
        }

        fun cancel() {
            val action = callback.getAndSet(null) ?: return
            runCatching(action).onFailure {
                Logger.getLogger(RunResourceScope::class.java.name)
                    .warning("Resource cancellation failed: ${it.javaClass.simpleName}")
            }
        }
    }
}
