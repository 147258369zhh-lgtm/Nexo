package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.core.safeLogType
import io.github.zhh_lgtm.nexo.run.TaskRuntimeReceipt

/** Persist the original wire value before reporting an outcome or letting the scheduler ACK it. */
internal suspend fun settleTaskReceipt(
    request: AgentTaskExecutionRequest,
    delivered: TaskRuntimeReceipt,
    readTerminalResult: suspend (String, String) -> TaskRuntimeReceipt?,
    store: () -> TaskReceiptStore,
    warn: (String) -> Unit,
): AgentTaskExecutionResult {
    val result = try {
        val terminal = if (delivered.isTerminalTaskReceipt(request.runtimeRunId)) delivered
            else readTerminalResult(request.runtimeRunId, request.definitionId)
        terminal?.also { store().save(request.taskRunId, it) }
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        warn("Scheduled task receipt unavailable: type=${failure.safeLogType()}")
        null
    } ?: return AgentTaskExecutionResult.Failed(RUNTIME_RESULT_UNCONFIRMED, "运行结果未完整返回，已保留待确认结果；未自动重放")
    return if (result.ok) {
        AgentTaskExecutionResult.Succeeded(result.runId, result.content, runtimeResultId = result.runId)
    } else {
        val errorCode = result.failureCode?.takeIf { it.matches(Regex("[A-Z][A-Z0-9_]{0,79}")) }
            ?: if (result.error == "已停止") "RUNTIME_STOPPED" else "RUNTIME_FAILED"
        val errorMessage = result.error.orEmpty().ifBlank { "Agent Runtime returned no result" }
        AgentTaskExecutionResult.Failed(
            code = errorCode,
            message = errorMessage,
            retryable = isTransientRuntimeFailure(errorCode, errorMessage),
            runtimeResultId = result.runId,
        )
    }
}

internal suspend fun TaskReceiptStore.acknowledgeTerminal(id: String, acknowledge: suspend (String) -> Boolean): Boolean {
    check(read(id)?.isTerminalTaskReceipt(id) == true)
    return acknowledge(id)
}
