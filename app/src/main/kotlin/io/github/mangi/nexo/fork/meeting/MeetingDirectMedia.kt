package io.github.mangi.nexo.fork.meeting

import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import android.content.Context
import io.github.mangi.nexo.agent.runtime.AgentExecutionPort
import io.github.mangi.nexo.agent.runtime.AgentRunCheckpointStore
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.mangi.nexo.agent.runtime.RuntimeDirectMediaActions
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.model.ConversationSubject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A meeting consumes direct media without routing the prompt through any participant. */
internal object MeetingDirectMedia {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val localRuns = MutableStateFlow<Map<String, AgentRunController>>(emptyMap())
    val runningRooms = localRuns.asStateFlow()

    fun stop(roomId: String) { localRuns.value[roomId]?.cancel() }

    fun start(context: Context, subject: ConversationSubject, request: AgentRuntimeWire.RunRequest): Boolean {
        require(subject.kind == ConversationSubject.Kind.MEETING && owns(subject, request.handoff, request.operation))
        val controller = AgentRunController()
        while (true) {
            val current = localRuns.value
            if (subject.id in current) return false
            if (localRuns.compareAndSet(current, current + (subject.id to controller))) break
        }
        val app = context.applicationContext
        // The room composable can disappear while the Runtime is waiting for approval or a provider.
        scope.launch {
            try {
                val result = AgentExecutionPort.runSuspend(app, request, onEvent = {}, controller = controller)
                if (result.contextSnapshotRef.isBlank() && result.runId == request.runId) {
                    consume(app, AgentRuntimeClient(app, AndroidAgentLogger), subject, result)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Do not ACK or retry submission after an uncertain result/consumer failure.
                AndroidAgentLogger.warn("Meeting direct media delivery failed: type=${failure.javaClass.simpleName}")
            } finally {
                localRuns.update { it - subject.id }
            }
        }
        return true
    }

    /** Reconcile in-flight and terminal state; recovery can never submit or execute any cloud call. */
    suspend fun recover(context: Context, subject: ConversationSubject) = withContext(Dispatchers.IO) {
        val client = AgentRuntimeClient(context, AndroidAgentLogger)
        val sessionId = NexoRunMapper.canonicalSessionId(subject.key).value
        try {
            var unavailable = 0
            while (subject.id !in localRuns.value) {
                val checkpoints = AgentRunCheckpointStore.list(context, NexoToolDescriptors::replayVerdict)
                    .filter { owns(subject, it.handoff, it.operation) }
                val active = client.queryActiveRuns() as? AgentRuntimeClient.ActiveRunsQuery.Known
                // Read terminal items AFTER active state to avoid mistaking a committing run for an interruption.
                val terminal = client.queryCompletedRuns(RuntimeDirectMediaActions.SOURCE) as? AgentRuntimeClient.CompletedRunsQuery.Known
                val settled = terminal?.runs.orEmpty().filter { owns(subject, it.handoff, it.result.operation) }
                settled.forEach { completed -> consume(context, client, subject, completed.result) }
                if (active == null || terminal == null) {
                    if (++unavailable == 3) break
                } else {
                    unavailable = 0
                    val settledIds = settled.mapTo(hashSetOf()) { it.result.runId }
                    checkpoints.filterNot { it.runId in settledIds || it.runId in active.runIds }.forEach { checkpoint ->
                        if (subject.id !in localRuns.value) {
                            consume(context, client, subject, AgentRuntimeWire.RunResult(checkpoint.runId, false, JSONObject().put("outcome_unknown", true).toString(),
                                "媒体请求已中断，结果未确认；请先核对原任务，不要重新提交。",
                                operation = AgentRuntimeWire.OP_DIRECT_MEDIA))
                        }
                    }
                    if (active.runs.none { it.handoffSource == RuntimeDirectMediaActions.SOURCE && it.conversationId == sessionId }) break
                }
                delay(2_000)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AndroidAgentLogger.warn("Meeting direct media recovery failed: type=${failure.javaClass.simpleName}")
        }
    }

    internal fun owns(subject: ConversationSubject, handoff: AgentRuntimeWire.EntryHandoff?, operation: String): Boolean =
        subject.kind == ConversationSubject.Kind.MEETING && operation == AgentRuntimeWire.OP_DIRECT_MEDIA &&
            RuntimeDirectMediaActions.subjectOrNull(handoff) == subject

    internal fun activity(result: AgentRuntimeWire.RunResult): MeetingToolActivity {
        val receipt = runCatching { JSONObject(result.content) }.getOrNull()
        val phase = when {
            receipt?.optBoolean("pending") == true || receipt?.optBoolean("outcome_unknown") == true -> MeetingToolPhase.UNKNOWN
            result.ok -> MeetingToolPhase.SUCCESS
            else -> MeetingToolPhase.FAILED
        }
        return MeetingToolActivity(result.runId, RuntimeDirectMediaActions.CALL_ROUND, RuntimeDirectMediaActions.CALL_ID,
            hosted = false, name = "直接媒体", phase = phase, result = RuntimeDirectMediaActions.displayResult(result),
            artifacts = RuntimeDirectMediaActions.resultArtifacts(result))
    }

    private suspend fun consume(context: Context, client: AgentRuntimeClient, subject: ConversationSubject,
        result: AgentRuntimeWire.RunResult) {
        if (result.operation != AgentRuntimeWire.OP_DIRECT_MEDIA) return
        if (MeetingRepository.recordDirectMediaResult(context, subject.id, activity(result))) client.ackResult(result.runId)
    }
}
