package io.github.mangi.nexo.fork.meeting

import android.content.Context
import androidx.room.withTransaction
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.nexo.data.repository.ConversationAttachments
import org.json.JSONObject

suspend fun MeetingStore<*>.contextWindowOverride(context: Context, roomId: String) =
    storage(context).dao.room(roomId)?.contextWindowOverride

/** Move the queued record, privacy marker, message and running status across the same commit. */
suspend fun MeetingStore<*>.beginTurn(
    context: Context,
    roomId: String,
    userMessageId: String,
    text: String,
    attachments: ConversationAttachments,
    includePrivate: Boolean,
    routing: MeetingRoutingDecision,
) {
    val (db, dao) = storage(context)
    db.withTransaction {
        check(dao.messageHeader(userMessageId) == null) { "Meeting turn already started" }
        setRoomStatus(context, roomId, MeetingRoomStatus.RUNNING)
        appendMessage(
            context, roomId, MeetingAuthorType.USER, null, "You",
            AgentFileReferencePromptCodec.format(text, attachments.files.map { it.reference }),
            attachments = attachments,
            messageId = userMessageId,
            onDeviceOnly = includePrivate,
            mentions = when (routing) {
                is MeetingRoutingDecision.Direct -> routing.mentions
                is MeetingRoutingDecision.Parallel -> routing.mentions
                is MeetingRoutingDecision.HostDispatch, is MeetingRoutingDecision.UnknownMentions -> emptyList()
            },
        )
    }
}

suspend fun MeetingStore<*>.startStageTask(
    context: Context,
    participant: MeetingParticipantEntity,
    prompt: String,
    stage: MeetingWorkflowStage,
): MeetingTaskEntity = storage(context).database.withTransaction {
    val task = createTask(context, participant.roomId, participant.profileName, prompt)
    updateTask(context, task, MeetingTaskStatus.RUNNING)
    appendEvent(context, participant.roomId, task.id, "workflow_task_bound",
        JSONObject().put("stage_id", stage.id).put("attempt", currentStageAttempt()).put("visibility", stage.visibility.name))
    task
}

suspend fun MeetingStore<*>.startResumeTask(
    context: Context,
    participant: MeetingParticipantEntity,
): MeetingTaskEntity = storage(context).database.withTransaction {
    val task = createTask(context, participant.roomId, participant.profileName,
        "续接已提交回答的原工具结果；不重放其他已结束或状态未知的会议阶段")
    setRoomStatus(context, participant.roomId, MeetingRoomStatus.RUNNING)
    updateTask(context, task, MeetingTaskStatus.RUNNING)
    task
}

private suspend fun MeetingDao.requireOpenTask(task: MeetingTaskEntity, participant: MeetingParticipantEntity? = null) {
    if (participant != null) check(task.roomId == participant.roomId && task.participantProfile == participant.profileName)
    val current = checkNotNull(taskInRoom(task.roomId, task.id))
    check(current.participantProfile == task.participantProfile &&
        current.status in setOf(MeetingTaskStatus.RUNNING, MeetingTaskStatus.QUEUED)) { "Meeting task already settled" }
}

/** Perform the runtime acknowledgement only after this entire transaction has returned. */
suspend fun MeetingStore<*>.commitParticipantReply(
    context: Context,
    participant: MeetingParticipantEntity,
    content: String,
    streamRunId: String?,
    onDeviceOnly: Boolean?,
    task: MeetingTaskEntity? = null,
    snapshot: AgentContextSnapshot? = null,
    includeOnDeviceHistory: Boolean = true,
    resumed: Boolean = false,
): MeetingMessageEntity {
    val (db, dao) = storage(context)
    val roomId = participant.roomId
    return db.withTransaction {
        if (task != null) dao.requireOpenTask(task, participant)
        val saved = appendMessage(context, roomId,
            if (participant.isHost) MeetingAuthorType.HOST else MeetingAuthorType.AGENT,
            participant.profileName, participant.displayName, content, taskId = task?.id,
            streamRunId = streamRunId, onDeviceOnly = onDeviceOnly)
        if (task != null) updateTask(context, task, MeetingTaskStatus.COMPLETED, resultMessageId = saved.id)
        if (snapshot != null) saveParticipantContext(
            context, roomId, participant.profileName, snapshot, saved.sortIndex,
            includeOnDeviceHistory = includeOnDeviceHistory,
        )
        if (resumed) {
            check(task != null)
            appendMessage(context, roomId, MeetingAuthorType.SYSTEM, null, "会议恢复",
                "已续接原成员的补充回答。此前其他会议阶段保持原状态，没有自动重放；请检查已有产物后决定后续工作。")
            setRoomStatus(context, roomId, MeetingRoomStatus.WAITING_FOR_USER)
        }
        saved
    }
}

suspend fun MeetingStore<*>.failParticipantTask(
    context: Context,
    task: MeetingTaskEntity,
    participant: MeetingParticipantEntity,
    content: String,
    error: String,
): MeetingMessageEntity {
    val (db, dao) = storage(context)
    return db.withTransaction {
        dao.requireOpenTask(task, participant)
        updateTask(context, task, MeetingTaskStatus.FAILED, errorMessage = error)
        appendMessage(context, task.roomId, MeetingAuthorType.SYSTEM,
            participant.profileName, participant.displayName, content, taskId = task.id)
    }
}

suspend fun MeetingStore<*>.failResumeTask(context: Context, task: MeetingTaskEntity) {
    val (db, dao) = storage(context)
    db.withTransaction {
        // Cancellation can arrive after a commit but before withTransaction delivers its return value.
        if (dao.taskInRoom(task.roomId, task.id)?.status == MeetingTaskStatus.COMPLETED) return@withTransaction
        dao.requireOpenTask(task)
        updateTask(context, task, MeetingTaskStatus.FAILED, errorMessage = "补充回答恢复中断，未重复提交")
        appendMessage(context, task.roomId, MeetingAuthorType.SYSTEM, null, "会议恢复",
            "补充回答已保存，但原成员续答未完成；请核对已有结果，没有重新派发整个会议。")
        setRoomStatus(context, task.roomId, MeetingRoomStatus.FAILED)
    }
}
