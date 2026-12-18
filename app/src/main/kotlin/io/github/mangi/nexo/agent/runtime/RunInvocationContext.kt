package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.zhh_lgtm.nexo.run.RunResourceScope
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.withContext

/**
 * Single immutable coroutine-context element carrying run-scoped invocation state across
 * dispatcher hops, with a single [ThreadContextElement] bridge for synchronous/JNI callbacks.
 */
internal data class RunInvocationContext(
    val controller: AgentRunController? = null,
    val resourceScope: RunResourceScope? = null,
    val nestedToolExecutor: AgentToolProtocol.ToolExecutor? = null,
    val toolInvocation: RuntimeInvocationScope.ToolInvocation? = null,
    val deviceTrace: DeviceExecutionTrace? = null,
    val egressRecipientCheck: (() -> Boolean)? = null,
    val mcpElicitation: Any? = null,
) : AbstractCoroutineContextElement(Key), ThreadContextElement<RunInvocationContext?> {

    override fun updateThreadContext(context: CoroutineContext): RunInvocationContext? {
        val previous = bridge.get()
        bridge.set(this)
        return previous
    }

    override fun restoreThreadContext(context: CoroutineContext, oldState: RunInvocationContext?) {
        if (oldState == null) bridge.remove() else bridge.set(oldState)
    }

    companion object Key : CoroutineContext.Key<RunInvocationContext> {
        private val bridge = ThreadLocal<RunInvocationContext?>()

        fun current(): RunInvocationContext? = bridge.get()

        fun currentOrEmpty(): RunInvocationContext = bridge.get() ?: RunInvocationContext()

        inline fun <T> withSyncUpdate(
            transform: (RunInvocationContext) -> RunInvocationContext,
            action: () -> T,
        ): T {
            val previous = bridge.get()
            val updated = transform(previous ?: RunInvocationContext())
            bridge.set(updated)
            return try {
                action()
            } finally {
                if (previous == null) bridge.remove() else bridge.set(previous)
            }
        }

        suspend inline fun <T> withSuspendUpdate(
            transform: (RunInvocationContext) -> RunInvocationContext,
            crossinline action: suspend () -> T,
        ): T {
            val next = transform(currentOrEmpty())
            return withContext(next) { action() }
        }
    }
}
