package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.zhh_lgtm.nexo.application.api.ReplayVerdict
import io.github.zhh_lgtm.nexo.run.AgentRunProcessIdentity
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.ConversationMessage

/**
 * 在途 run 的 UI 事件、完整脱敏 transcript 与模型上下文快照。
 * 统一委托给单事实源 [RunJournal]（`nexo_run.db`），全 suspend，零 `runBlocking`。
 */
object AgentRunCheckpointStore {
    suspend fun start(
        context: Context,
        request: AgentRuntimeWire.RunRequest,
        ownerInstanceId: String = AgentRunProcessIdentity.id,
        now: Long = System.currentTimeMillis(),
    ): Boolean = RunJournal.get(context).startInFlight(request, ownerInstanceId, now)

    suspend fun append(
        context: Context,
        runId: String,
        sortIndex: Int,
        event: AgentEvent,
        now: Long = System.currentTimeMillis(),
    ) = RunJournal.get(context).appendInFlightEvent(runId, sortIndex, event, now)

    /** 返回所有未确认 run；是否 active 或已完成由恢复协调器结合 Runtime 状态判断。 */
    suspend fun list(
        context: Context,
        verdictFor: (String) -> ReplayVerdict,
    ): List<AgentRunCheckpoint> = RunJournal.get(context).listInFlight(verdictFor)

    suspend fun saveTranscript(context: Context, runId: String, transcript: List<ConversationMessage>) =
        RunJournal.get(context).saveInFlightTranscript(runId, transcript)

    suspend fun saveContext(context: Context, runId: String, snapshot: AgentContextSnapshot) =
        RunJournal.get(context).saveInFlightContext(runId, snapshot)

    suspend fun remove(context: Context, runId: String) = RunJournal.get(context).removeInFlight(runId)
}
