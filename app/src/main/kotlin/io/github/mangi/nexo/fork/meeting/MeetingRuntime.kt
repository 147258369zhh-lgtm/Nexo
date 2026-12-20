package io.github.mangi.nexo.fork.meeting

import android.content.Context
import io.github.mangi.nexo.agent.model.AutomaticTitleGenerator
import io.github.mangi.nexo.fork.a2a.A2AAgentRepository
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.fork.a2a.A2AHttpClient
import io.github.mangi.nexo.fork.a2a.a2aPeerPolicyForManualEndpoint
import java.util.UUID
import io.github.mangi.nexo.core.AndroidAgentLogger

/** Bind the meeting engine to application-owned persistence, title provider and peer transport. */
internal object MeetingRuntime : MeetingTurnEngine(
    MeetingRepository, MeetingJobBridge, MeetingRoomCreationBridge, DefaultMeetingParticipantRuntime,
    MeetingExecutionTranscript, { AutomaticTitleGenerator.isModelFallback(it) },
    titleGenerator = AutomaticTitleGenerator(),
    logger = AndroidAgentLogger,
) {
    override fun prepareMemory(context: Context) {
        io.github.mangi.nexo.agent.memory.MemoryAutomationSettingsStore.touch(context)
    }

    override suspend fun captureMemory(
        context: Context, roomId: String, userMessageId: String, text: String, confirmedConclusion: String?,
    ) {
        val memory = io.github.zhh_lgtm.nexo.memory.SubjectMemory.access(meetingId = roomId)
        io.github.mangi.nexo.agent.memory.MemoryAutomationCapture.capture(context, "meeting-$roomId-$userMessageId",
            "${memory.owner.key}/message:$userMessageId", text, memory.readable,
            confirmedConclusion = confirmedConclusion)
    }

    override fun committedUserAnswers(context: Context, runId: String): String? = runCatching {
        io.github.mangi.nexo.data.repository.NexoExecutionStore(context).use { store ->
            committedMeetingAnswers(runId, store::timeline) { ref ->
                io.github.mangi.nexo.agent.workflow.WorkflowRevisionStore(context).readCommitted("input", ref)
            }
        }
    }.onFailure {
        it.rethrowMeetingControl()
        AndroidAgentLogger.warn("Meeting input evidence unavailable: type=${it.javaClass.simpleName}")
    }.getOrNull()

    override suspend fun completeAsRemoteA2AParticipant(
        context: Context,
        participant: MeetingParticipantEntity,
        remoteAgentId: String,
        prompt: String,
    ): String {
        val dao = A2ADatabase.get(context).dao()
        val agent = dao.agent(remoteAgentId)
            ?.takeIf { it.enabled }
            ?: error("A2A 参与者不存在或已停用")
        return A2AHttpClient(a2aPeerPolicyForManualEndpoint(agent.endpointUrl)).use { client ->
            val repository = A2AAgentRepository(
                context = context,
                client = client,
                dao = dao,
            )
            val localTaskId = "meeting-${participant.roomId}-${participant.profileName}-${UUID.randomUUID()}"
            MeetingJobBridge.withAttachedRemoteBinding(context, participant.roomId, agent.id, localTaskId) {
                repository.completeParticipantCall(dao, agent.id, localTaskId, prompt, AndroidAgentLogger)
            }
        }
    }
}
