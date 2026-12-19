package io.github.mangi.nexo.fork.meeting

import android.content.Context
import org.json.JSONObject

internal class MeetingWorkflowSession(
    private val store: MeetingStore<*>,
    private val jobs: MeetingJobs,
    private val creation: MeetingRoomCreation,
    private val context: Context,
    private val roomId: String,
) : MeetingWorkflowHost {
    override suspend fun models() = creation.loadOptions(context).models

    override suspend fun note(text: String) {
        store.appendMessage(context, roomId, MeetingAuthorType.SYSTEM, null, "会议流程", text)
    }

    override suspend fun setRoomStatus(status: String) = store.setRoomStatus(context, roomId, status)

    override suspend fun checkpoint(type: String, payload: JSONObject) =
        store.appendEvent(context, roomId, null, type, payload)

    override fun parallelism(requested: Int) = MeetingLoadLimit.current(context, requested)

    override suspend fun runStage(
        workflowRunId: String,
        stageId: String,
        actorProfile: String,
        execute: suspend () -> MeetingWorkflowArtifact,
    ) = jobs.withWorkflowStageJob(context, roomId, workflowRunId, stageId, actorProfile) { execute() }
}
