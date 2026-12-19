package io.github.mangi.nexo.agent.model

import io.github.zhh_lgtm.nexo.run.RunCancellationHandle
import io.github.zhh_lgtm.nexo.run.RunResourceScope
import kotlinx.coroutines.CancellationException

/**
 * Minimal cancellation and call-binding contract shared by `:agent-model` HTTP executors
 * and `:agent-gateway` streaming handlers without coupling to `:app`'s `AgentRunController`.
 */
interface ModelCallControl : RunCancellationHandle {
    val isCancelled: Boolean
    fun cancel()
}

/** Lightweight standalone [ModelCallControl] for gateway requests and module unit tests. */
class SimpleModelCallControl(
    cancelMessage: String = "Model call cancelled",
) : ModelCallControl {
    private val scope = RunResourceScope { CancellationException(cancelMessage) }

    override val isCancelled: Boolean get() = scope.isClosed

    override fun cancel() = scope.close()

    override fun throwIfCancelled() = scope.checkActive()

    override fun registerCancel(cancel: () -> Unit): AutoCloseable = scope.register(cancel)
}
