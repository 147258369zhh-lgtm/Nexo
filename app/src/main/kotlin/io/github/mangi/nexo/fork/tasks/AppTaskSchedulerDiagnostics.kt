package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.agent.runtime.AgentAppContext
import io.github.zhh_lgtm.nexo.metrics.RuntimePhase
import io.github.mangi.nexo.agent.runtime.RuntimePhaseMetrics
import io.github.zhh_lgtm.nexo.metrics.RuntimePhaseOutcome
import io.github.mangi.nexo.fork.diagnostics.RuntimeDebugTrace

internal object AppTaskSchedulerDiagnostics : TaskSchedulerDiagnostics {
    override fun taskTick(executedRuns: Int, queuedRuns: Int) {
        RuntimeDebugTrace.taskTick(executedRuns, queuedRuns)
    }

    override fun taskFailure(code: String) {
        RuntimeDebugTrace.taskFailure(code)
    }

    override fun claimed(runtimeRunId: String, queueMillis: Long?) {
        if (queueMillis != null) {
            runCatching {
                RuntimePhaseMetrics.record(
                    AgentAppContext.resolve(), RuntimePhase.TASK_QUEUE, queueMillis, RuntimePhaseOutcome.SUCCESS, runtimeRunId,
                )
            }.onFailure {
                io.github.mangi.nexo.core.AndroidAgentLogger.warn("Task queue metrics unavailable: " + it.javaClass.simpleName)
            }
        }
        io.github.mangi.nexo.core.AndroidAgentLogger.info("Scheduled task claimed; execution starting")
    }
}
