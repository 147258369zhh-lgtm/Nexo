package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.run.DeviceExecutionStage
import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionTrace
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.mcp.McpElicitationScope
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.zhh_lgtm.nexo.run.RunResourceScope
import kotlinx.coroutines.withContext

/** Only the host knows the controller, tool executor, and private recovery state. */
data class RunInvocationContext(
    val controller: AgentRunController? = null,
    val resourceScope: RunResourceScope? = null,
    val nestedToolExecutor: AgentToolProtocol.ToolExecutor? = null,
    val toolInvocation: ToolInvocation? = null,
    val deviceTrace: DeviceExecutionTrace? = null,
    val egressRecipientCheck: (() -> Boolean)? = null,
    val mcpElicitation: McpElicitationScope.Binding? = null,
) : RunExecutionScope() {
    override val invocationCancellation get() = resourceScope
    override val executionIdentity get() = controller?.executionIdentity
    override val isOnDeviceOnly: Boolean get() = controller?.isOnDeviceOnly == true
    override fun onDeviceProcessingRequired(stop: () -> Unit) = controller?.onDeviceProcessingRequired(stop)

    // AgentRunController already binds both the run and the current resource scope.
    override fun registerCancel(cancel: () -> Unit): AutoCloseable? =
        controller?.registerCancel(cancel) ?: resourceScope?.register(cancel)

    override fun throwIfCancelled() {
        controller?.throwIfCancelled() ?: resourceScope?.checkActive()
    }

    override fun throwIfStopped() {
        controller?.throwIfStopped() ?: resourceScope?.checkActive()
    }

    override fun recordDeviceExecution(channel: DeviceExecutionChannel, stage: DeviceExecutionStage) {
        deviceTrace?.record(channel, stage)
    }

    companion object {
        fun current(): RunInvocationContext? = RunExecutionScope.current() as? RunInvocationContext

        fun currentOrEmpty(): RunInvocationContext = current() ?: RunInvocationContext()

        fun <T> withSyncUpdate(
            transform: (RunInvocationContext) -> RunInvocationContext,
            action: () -> T,
        ): T = transform(currentOrEmpty()).withSyncScope(action)

        suspend fun <T> withSuspendUpdate(
            transform: (RunInvocationContext) -> RunInvocationContext,
            action: suspend () -> T,
        ): T = withContext(transform(currentOrEmpty())) { action() }
    }
}
