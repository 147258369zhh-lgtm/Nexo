package io.github.mangi.nexo.fork.meeting

import android.content.Context
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.data.repository.ResolvedSubagentConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** Meeting orchestration shapes tasks; this port resolves models and uses the shared Runtime. */
interface MeetingParticipantRuntime {
    suspend fun configuration(
        participant: MeetingParticipantEntity,
        candidateRoutingEnabled: Boolean = false,
        requiresTools: Boolean = true,
        requiresVision: Boolean = false,
        /** 调用方已知的本轮请求输入估算；拿不到时保持 0。 */
        estimatedInputTokens: Int = 0,
    ): ResolvedSubagentConfig
    fun execute(context: Context, request: AgentRuntimeWire.RunRequest, onEvent: (AgentEvent) -> Unit): AgentRuntimeWire.RunResult
    suspend fun executeSuspend(
        context: Context,
        request: AgentRuntimeWire.RunRequest,
        onEvent: (AgentEvent) -> Unit,
    ): AgentRuntimeWire.RunResult = runInterruptible(Dispatchers.IO) { execute(context, request, onEvent) }
    suspend fun cancel(context: Context, runId: String)
    fun acknowledge(context: Context, runId: String): Boolean = false
}
