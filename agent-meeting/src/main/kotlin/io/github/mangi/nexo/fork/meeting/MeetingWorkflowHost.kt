package io.github.mangi.nexo.fork.meeting

import org.json.JSONObject

interface MeetingWorkflowModel {
    val providerId: String
    val modelId: String
    val supportsTools: Boolean
    val diversityIdentity: String
}

/** The host owns persistence, job leases, and the current model catalog. */
interface MeetingWorkflowHost {
    suspend fun models(): List<MeetingWorkflowModel>
    suspend fun note(text: String)
    suspend fun setRoomStatus(status: String)
    suspend fun checkpoint(type: String, payload: JSONObject)
    fun parallelism(requested: Int): Int
    suspend fun runStage(
        workflowRunId: String,
        stageId: String,
        actorProfile: String,
        execute: suspend () -> MeetingWorkflowArtifact,
    ): MeetingWorkflowArtifact
}
