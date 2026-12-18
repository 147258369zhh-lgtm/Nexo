package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.zhh_lgtm.nexo.run.RunResourceScope
import kotlin.coroutines.CoroutineContext

/** Trusted run-scoped invocation boundary backed by [RunInvocationContext] (zero ThreadLocals here). */
internal object RuntimeInvocationScope {
    init {
        io.github.mangi.nexo.agent.web.WebHttpCancellationBridge.registerCancel = { cancel ->
            controller?.register(cancel)?.let { binding -> AutoCloseable { binding.close() } }
        }
    }

    data class ToolInvocation(
        val callId: String,
        val toolName: String,
        val providerId: String,
        val model: String,
        val messagesJson: String,
        val hasLazyDiscovery: Boolean = false,
        val embeddedModel: Boolean = false,
        val operationId: String = "",
    )

    val toolInvocation: ToolInvocation? get() = RunInvocationContext.current()?.toolInvocation
    val controller: AgentRunController? get() = RunInvocationContext.current()?.controller
    val resourceScope: RunResourceScope? get() = RunInvocationContext.current()?.resourceScope
    val nestedToolExecutor: AgentToolProtocol.ToolExecutor? get() = RunInvocationContext.current()?.nestedToolExecutor

    /** Captures the active [RunInvocationContext] element for propagation across coroutine dispatchers. */
    fun coroutineContext(controller: AgentRunController? = this.controller): CoroutineContext {
        val current = RunInvocationContext.currentOrEmpty()
        return if (current.controller === controller) current else current.copy(controller = controller)
    }

    fun isEgressRecipientCurrent(): Boolean =
        RunInvocationContext.current()?.egressRecipientCheck?.invoke() ?: true

    fun <T> withEgressRecipientCheck(check: (() -> Boolean)?, action: () -> T): T =
        RunInvocationContext.withSyncUpdate({ it.copy(egressRecipientCheck = check) }, action)

    suspend fun <T> withEgressRecipientCheckSuspend(check: (() -> Boolean)?, action: suspend () -> T): T =
        RunInvocationContext.withSuspendUpdate({ it.copy(egressRecipientCheck = check) }, action)

    fun recordDeviceExecution(channel: DeviceExecutionChannel, stage: DeviceExecutionStage) {
        RunInvocationContext.current()?.deviceTrace?.record(channel, stage)
    }

    fun <T> withDeviceExecutionTrace(trace: DeviceExecutionTrace?, action: () -> T): T =
        RunInvocationContext.withSyncUpdate({ it.copy(deviceTrace = trace) }, action)

    suspend fun <T> withDeviceExecutionTraceSuspend(trace: DeviceExecutionTrace?, action: suspend () -> T): T =
        RunInvocationContext.withSuspendUpdate({ it.copy(deviceTrace = trace) }, action)

    fun <T> withToolInvocation(value: ToolInvocation, action: () -> T): T =
        RunInvocationContext.withSyncUpdate({ it.copy(toolInvocation = value) }, action)

    suspend fun <T> withToolInvocationSuspend(value: ToolInvocation, action: suspend () -> T): T =
        RunInvocationContext.withSuspendUpdate({ it.copy(toolInvocation = value) }, action)

    fun <T> withResources(scope: RunResourceScope, action: () -> T): T =
        RunInvocationContext.withSyncUpdate({ it.copy(resourceScope = scope) }) {
            scope.checkActive()
            action()
        }

    suspend fun <T> withResourcesSuspend(scope: RunResourceScope, action: suspend () -> T): T =
        RunInvocationContext.withSuspendUpdate({ it.copy(resourceScope = scope) }) {
            scope.checkActive()
            action()
        }

    fun <T> withNestedTools(executor: AgentToolProtocol.ToolExecutor, action: () -> T): T =
        RunInvocationContext.withSyncUpdate({ it.copy(nestedToolExecutor = executor) }, action)

    suspend fun <T> withNestedToolsSuspend(executor: AgentToolProtocol.ToolExecutor, action: suspend () -> T): T =
        RunInvocationContext.withSuspendUpdate({ it.copy(nestedToolExecutor = executor) }, action)

    fun <T> withController(controller: AgentRunController, action: () -> T): T =
        RunInvocationContext.withSyncUpdate({ it.copy(controller = controller) }, action)

    suspend fun <T> withControllerSuspend(controller: AgentRunController, action: suspend () -> T): T =
        RunInvocationContext.withSuspendUpdate({ it.copy(controller = controller) }, action)
}
