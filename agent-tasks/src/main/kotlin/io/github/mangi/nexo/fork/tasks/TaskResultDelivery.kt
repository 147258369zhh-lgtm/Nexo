package io.github.mangi.nexo.fork.tasks

interface TaskResultDelivery {
    suspend fun onSucceeded(runId: String, runtimeRunId: String, result: AgentTaskExecutionResult.Succeeded)
    suspend fun onFailed(runId: String, runtimeRunId: String, code: String, message: String, retryQueued: Boolean)
    suspend fun onInterrupted(runId: String, runtimeRunId: String, code: String, message: String)
    suspend fun onSkipped(runId: String)
    suspend fun deliverPendingAlerts()
}
