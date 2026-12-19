package io.github.mangi.nexo.agent.runtime

import android.content.Context

/** 终态先落盘，入口成功提交后 ACK；统一委托给单事实源 [RunJournal]（`nexo_run.db`），零 `runBlocking`。 */
object AgentRuntimeResultStore {
    /** 返回 false 表示同一 run 已先收到 ACK，不应在 ACK 之后重新写回待交付队列。 */
    suspend fun add(context: Context, completedRun: AgentRuntimeWire.CompletedRun): Boolean =
        RunJournal.get(context).addTerminalResult(completedRun)

    suspend fun list(context: Context): List<AgentRuntimeWire.CompletedRun> =
        RunJournal.get(context).listTerminalResults()

    suspend fun pendingPage(
        context: Context,
        source: String? = null,
        afterCreatedAt: Long = Long.MIN_VALUE,
        afterRunId: String = "",
    ): List<AgentRuntimeWire.CompletedRun> =
        RunJournal.get(context).pendingResultPage(source, afterCreatedAt, afterRunId)

    suspend fun readOwned(context: Context, runId: String, owner: String): AgentRuntimeWire.CompletedRun? =
        RunJournal.get(context).readOwnedResult(runId, owner)

    /** Scheduled results are bound to the exact Runtime attempt and its owning task definition. */
    suspend fun readScheduledResult(context: Context, runId: String, definitionId: String): AgentRuntimeWire.RunResult? {
        val completed = readOwned(context, runId, definitionId) ?: return null
        if (completed.handoff.source != AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE || completed.handoff.id != runId) {
            return null
        }
        return completed.result.takeIf {
            it.operation == AgentRuntimeWire.OP_CHAT && it.runId == runId && it.pause == null && it.contextSnapshotRef.isBlank()
        }
    }

    suspend fun remove(context: Context, runId: String, source: String? = null) =
        RunJournal.get(context).acknowledgeResult(runId, source)
}
