package io.github.mangi.nexo.fork.meeting

import android.content.Context
import io.github.mangi.nexo.agent.runtime.AgentExecutionService
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import io.github.mangi.nexo.fork.diagnostics.RuntimeDebugTrace
import io.github.mangi.nexo.agent.runtime.RecoveredRunInputStore

internal object MeetingRunCoordinator : MeetingRuns(
    store = MeetingRepository,
    jobs = MeetingJobBridge,
    acquire = { context, id, stop -> AgentExecutionService.acquire(context, id, onStop = stop) },
    release = AgentExecutionService::release,
    inputStore = { RecoveredRunInputStore(it) },
    resume = { app, participant, input -> MeetingRuntime.resumeInput(app, participant, input) },
    execute = { context, room, turn ->
        RuntimeDebugTrace.meetingStarted(room)
        try {
            MeetingRuntime.runTurn(
                context = context,
                roomId = room,
                rawText = turn.text,
                attachments = turn.attachments,
                userMessageId = turn.id,
                forceNewWorkflowRound = turn.forceNewWorkflowRound,
            )
        } finally {
            RuntimeDebugTrace.meetingFinished(room)
        }
    },
) {
    suspend fun runScheduled(
        context: Context,
        roomId: String,
        rawText: String,
        toolPolicy: AgentToolPolicy,
        runtime: MeetingParticipantRuntime = DefaultMeetingParticipantRuntime,
        quietProgress: Boolean = false,
        parentJobId: String? = null,
    ): MeetingTurnOutcome =
        executeScheduled(context, roomId, rawText, parentJobId) { turnId ->
            MeetingRuntime.runTurnOutcome(
                context = context.applicationContext,
                roomId = roomId,
                rawText = rawText,
                toolPolicy = toolPolicy,
                runtime = runtime,
                userMessageId = turnId,
                quietProgress = quietProgress,
            )
        }
}
