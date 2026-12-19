package io.github.mangi.nexo.fork.tasks

import io.github.zhh_lgtm.nexo.run.TaskRuntimeReceipt

/** Thin seam around AgentRuntime; this phase does not duplicate the runtime executor. */
fun interface AgentTaskRunner {
    suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult

    /** Reconcile clicks that reached the inbox before WAITING_AUTH became durable. */
    suspend fun onApprovalWaiting(runId: String, approvalId: String) = Unit

    /** Read a committed decision without consuming it. The executor revalidates and claims before dispatch. */
    suspend fun readStepDecision(
        runId: String, approvalId: String, step: WorkflowStep, prompt: String,
    ): StepDecision? = null

    /** Detached Runtime attempts; null when the owner cannot be queried. */
    suspend fun activeRuntimeIds(): Set<String>? = emptySet()

    /** Reads only an already persisted terminal result; never executes or reattaches a model run. */
    suspend fun readTerminalResult(runtimeRunId: String, definitionId: String):
        TaskRuntimeReceipt? = null

    /** Reads a persisted receipt for the original dispatch; never submits or queries the peer. */
    suspend fun readA2ADispatchReceipt(run: AgentTaskRunEntity): AgentTaskA2ADispatchReceipt? = null

    /** Called only after the task state or settled workflow checkpoint is durable. */
    suspend fun acknowledge(result: AgentTaskExecutionResult) { }
}

fun interface AgentTaskRuntimeCanceller {
    suspend fun cancel(runtimeRunId: String)
}

/** Cancels the remote work bound to a logical run; failures are best effort after the local fence. */
fun interface AgentTaskRemoteCanceller {
    suspend fun cancel(agentId: String, remoteTaskId: String)
}

interface TaskReceiptStore {
    fun save(taskRunId: String, result: TaskRuntimeReceipt)
    fun read(runtimeRunId: String, taskRunId: String? = null): TaskRuntimeReceipt?
}

interface TaskSchedulerDiagnostics {
    fun taskTick(executedRuns: Int, queuedRuns: Int)
    fun taskFailure(code: String)
    fun claimed(runtimeRunId: String, queueMillis: Long?)
}
