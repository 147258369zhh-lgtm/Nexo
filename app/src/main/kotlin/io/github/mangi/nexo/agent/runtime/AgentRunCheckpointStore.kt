package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.ConversationMessage

/**
 * 在途 run 的 UI 事件、完整脱敏 transcript 与模型上下文快照。
 * 统一委托给单事实源 [RunJournal]（`nexo_run.db`），全 suspend，零 `runBlocking`。
 */
internal object AgentRunCheckpointStore {
    data class Checkpoint(
        val runId: String,
        val ownerInstanceId: String,
        val handoff: AgentRuntimeWire.EntryHandoff,
        val events: List<AgentEvent>,
        val createdAt: Long,
        val updatedAt: Long,
        val contextSnapshot: AgentContextSnapshot? = null,
        val operation: String = AgentRuntimeWire.OP_CHAT,
        val transcript: List<ConversationMessage> = emptyList(),
        val rewriteTargetMessageId: String? = null,
    )

    suspend fun start(
        context: Context,
        request: AgentRuntimeWire.RunRequest,
        ownerInstanceId: String = AgentRuntimeProcessIdentity.id,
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
    suspend fun list(context: Context): List<Checkpoint> = RunJournal.get(context).listInFlight()

    suspend fun saveTranscript(context: Context, runId: String, transcript: List<ConversationMessage>) =
        RunJournal.get(context).saveInFlightTranscript(runId, transcript)

    suspend fun saveContext(context: Context, runId: String, snapshot: AgentContextSnapshot) =
        RunJournal.get(context).saveInFlightContext(runId, snapshot)

    suspend fun remove(context: Context, runId: String) = RunJournal.get(context).removeInFlight(runId)
}
