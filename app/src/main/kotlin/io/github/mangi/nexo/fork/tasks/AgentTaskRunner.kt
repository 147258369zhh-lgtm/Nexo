package io.github.mangi.nexo.fork.tasks

/** Thin seam around AgentRuntime; this phase does not duplicate the runtime executor. */
internal fun interface AgentTaskRunner {
    suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult

    /** Detached Runtime attempts; null when the owner cannot be queried. */
    suspend fun activeRuntimeIds(): Set<String>? = emptySet()

    /** Reads only an already persisted terminal result; never executes or reattaches a model run. */
    suspend fun readTerminalResult(runtimeRunId: String, definitionId: String):
        io.github.mangi.nexo.agent.runtime.AgentRuntimeWire.RunResult? = null

    /** Reads a persisted receipt for the original dispatch; never submits or queries the peer. */
    suspend fun readA2ADispatchReceipt(run: AgentTaskRunEntity): AgentTaskA2ADispatchReceipt? = null

    /** Called only after the task state or settled workflow checkpoint is durable. */
    suspend fun acknowledge(result: AgentTaskExecutionResult) { }
}

internal fun interface AgentTaskRuntimeCanceller {
    suspend fun cancel(runtimeRunId: String)
}

/** Cancels the remote work bound to a logical run; failures are best effort after the local fence. */
internal fun interface AgentTaskRemoteCanceller {
    suspend fun cancel(agentId: String, remoteTaskId: String)
}
