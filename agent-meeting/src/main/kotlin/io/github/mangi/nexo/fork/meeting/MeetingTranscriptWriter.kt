package io.github.mangi.nexo.fork.meeting

import android.content.Context
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.core.AndroidAgentLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** The actual local/IPC execution boundary; no Room writes are performed by its event callback. */
abstract class MeetingTranscriptWriter(private val store: MeetingStore<*>) {
    suspend fun <T> run(
        context: Context,
        participant: MeetingParticipantEntity,
        runId: String,
        taskId: String?,
        recordStreams: Boolean = true,
        execute: ((AgentEvent) -> Unit) -> T,
    ): T {
        return runSuspend(context, participant, runId, taskId, recordStreams) { emit ->
            runInterruptible(Dispatchers.IO) { execute(emit) }
        }
    }

    suspend fun <T> runSuspend(
        context: Context,
        participant: MeetingParticipantEntity,
        runId: String,
        taskId: String?,
        recordStreams: Boolean = true,
        thinkingOnly: Boolean = false,
        execute: suspend ((AgentEvent) -> Unit) -> T,
    ): T {
        val recorder = MeetingRunEventRecorder(
            runId = runId,
            persistWait = { store.recordAccessibilityWait(context, participant.roomId,
                participant.profileName, participant.displayName, runId, it, taskId) },
            persistTool = { store.recordToolActivity(context, participant.roomId,
                participant.profileName, participant.displayName, participant.isHost, taskId, it) },
            persistStream = { activity ->
                if (!thinkingOnly || activity.kind == AgentEvent.AssistantBlockKind.THINKING) {
                    store.recordStreamActivity(context, participant.roomId,
                        participant.profileName, participant.displayName, participant.isHost, taskId, activity)
                }
            },
            persistApproval = { store.appendEvent(context, participant.roomId, taskId,
                "approval_wait:$runId:${it.approvalId}", org.json.JSONObject()
                    .put("profile", participant.profileName).put("phase", it.phase.name)) },
            recordStreams = recordStreams || thinkingOnly,
            onFailure = { AndroidAgentLogger.warn("Meeting transcript persistence failed: ${it.javaClass.simpleName}") },
        )
        return try { execute(recorder::accept) }
        finally {
            if (!recorder.finish()) AndroidAgentLogger.warn("Meeting transcript was not fully persisted")
        }
    }
}
