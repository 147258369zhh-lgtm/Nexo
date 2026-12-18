package io.github.mangi.nexo.fork.meeting

import io.github.mangi.nexo.fork.jobs.jobKernelForContext
import android.content.Context
import androidx.room.withTransaction
import io.github.mangi.nexo.agent.accessibility.AccessibilityWaitPhase
import io.github.mangi.nexo.agent.accessibility.textResource
import io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.data.repository.ConversationAttachmentDrafts
import io.github.mangi.nexo.fork.jobs.NexoJobKernel
import io.github.zhh_lgtm.nexo.kernel.api.JobDomain
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * Unified Meeting Room crash recovery & pending turn retention extracted from [MeetingRepository].
 *
 * Reconciles stale [NexoJobKernel] leases (`MEETING_TURN`, `MEETING_WORKFLOW_STAGE`, `SUBAGENT_TASK`)
 * alongside persisted `meeting_rooms` / `meeting_tasks` / workflow checkpoints without replaying
 * external side effects.
 */
internal object MeetingJobRecovery {
    /** Save acceptance before the composer can clear input. Recovery never runs this work again. */
    suspend fun persistPendingTurn(
        context: Context,
        roomId: String,
        turn: QueuedMeetingTurn,
    ): QueuedMeetingTurn {
        val drafts = ConversationAttachmentDrafts.get(context)
        val owned = turn.copy(attachments = drafts.materialize(turn.attachments))
        val db = MeetingDatabase.get(context)
        db.withTransaction {
            checkNotNull(db.meetingDao().room(roomId)) { "会议室不存在" }
            MeetingRepository.appendEvent(
                context = context,
                roomId = roomId,
                taskId = null,
                type = "pending_turn:${turn.id}",
                payload = JSONObject()
                    .put("text", owned.text)
                    .put("attachments", drafts.encode(owned.attachments)),
            )
        }
        return owned
    }

    suspend fun forgetPendingTurn(context: Context, roomId: String, id: String) =
        MeetingDatabase.get(context).meetingDao().deleteEventType(roomId, "pending_turn:$id")

    /** 将 Runtime 等待阶段呈现在原会议消息流；相同断线更新原位置，不挤出新对话。 */
    suspend fun recordAccessibilityWait(
        context: Context,
        roomId: String,
        profile: String,
        author: String,
        runId: String,
        event: AgentEvent.AccessibilityWaiting,
        taskId: String? = null,
    ) {
        val database = MeetingDatabase.get(context)
        database.withTransaction {
            val dao = database.meetingDao()
            val room = dao.room(roomId) ?: return@withTransaction
            if (event.phase == AccessibilityWaitPhase.WAITING && room.status != MeetingRoomStatus.RUNNING) return@withTransaction
            val messageId = "accessibility-$runId-${event.outage}"
            val type = "accessibility_wait:$messageId"
            val previousEvent = dao.latestEvent(roomId, type)
            val previous = previousEvent?.let { JSONObject(it.payloadJson).optString("phase") }
            if (previous == event.phase.wireValue || (previous != null && previous != "waiting")) return@withTransaction
            val existing = dao.message(messageId)
            val now = System.currentTimeMillis()
            val content = context.getString(io.github.mangi.nexo.R.string.accessibility_wait_title) +
                "\n" + context.getString(event.phase.textResource())
            dao.insertMessage(
                existing?.copy(content = content, taskId = taskId ?: existing.taskId) ?: MeetingMessageEntity(
                    id = messageId,
                    roomId = roomId,
                    sortIndex = dao.maxMessageSortIndex(roomId) + 1,
                    authorType = MeetingAuthorType.SYSTEM,
                    authorProfile = profile,
                    authorName = author,
                    content = content,
                    taskId = taskId,
                    createdAt = now,
                ),
            )
            dao.insertEvent(
                MeetingEventEntity(
                    roomId = roomId,
                    taskId = taskId ?: previousEvent?.taskId,
                    type = type,
                    payloadJson = JSONObject().put("run_id", runId).put("profile", profile).put("author", author)
                        .put("outage", event.outage).put("phase", event.phase.wireValue).toString(),
                    createdAt = now,
                ),
            )
            dao.updateRoom(room.copy(updatedAt = now))
        }
    }

    suspend fun recoverInterruptedRuns(
        context: Context,
        jobKernel: NexoJobKernel = jobKernelForContext(context),
    ): Int = MeetingRepository.lifecycleMutex.withLock {
        val dao = MeetingDatabase.get(context).meetingDao()
        val turnReport = jobKernel.recoverStaleLeases(JobDomain.MEETING_TURN)
        val stageReport = jobKernel.recoverStaleLeases(JobDomain.MEETING_WORKFLOW_STAGE)
        val specialistReport = jobKernel.recoverStaleLeases(JobDomain.SUBAGENT_TASK)
        val staleKernelRoomIds = linkedSetOf<String>()
        (turnReport.recoveredJobIds + stageReport.recoveredJobIds + specialistReport.recoveredJobIds)
            .forEach { jobId ->
                val record = jobKernel.store.get(jobId) ?: return@forEach
                when (record.domain) {
                    JobDomain.MEETING_TURN, JobDomain.MEETING_WORKFLOW_STAGE -> {
                        staleKernelRoomIds += record.subjectId
                    }
                    JobDomain.SUBAGENT_TASK -> {
                        if (record.subjectId.startsWith("meeting:")) {
                            staleKernelRoomIds += record.subjectId.removePrefix("meeting:")
                        }
                    }
                    JobDomain.SCHEDULED_TASK -> Unit
                }
            }

        val recoverableById = linkedMapOf<String, MeetingRoomEntity>()
        dao.recoverableRooms().forEach { recoverableById[it.id] = it }
        staleKernelRoomIds.forEach { roomId ->
            if (roomId !in recoverableById) {
                dao.room(roomId)?.let { recoverableById[it.id] = it }
            }
        }

        var recovered = 0
        recoverableById.values.forEach { room ->
            if (MeetingRunCoordinator.isRunning(room.id)) return@forEach
            recoverRoomState(context, dao, room)
            recovered++
        }
        recoverPendingTurnInputs(context)
        recovered
    }

    /** Stopped follow-ups remain visible with their attachments, but are never silently executed. */
    suspend fun retainUnstartedTurns(
        context: Context,
        roomId: String,
        turns: List<QueuedMeetingTurn>,
    ) {
        if (turns.isEmpty()) return
        val dao = MeetingDatabase.get(context).meetingDao()
        if (dao.room(roomId) == null) return
        var retained = 0
        turns.forEach { turn ->
            if (dao.message(turn.id) != null) {
                MeetingRepository.forgetPendingTurn(context, roomId, turn.id)
                return@forEach
            }
            MeetingRepository.appendMessage(
                context = context,
                roomId = roomId,
                authorType = MeetingAuthorType.USER,
                authorProfile = null,
                authorName = "You",
                content = AgentFileReferencePromptCodec.format(
                    turn.text,
                    turn.attachments.files.map { it.reference },
                ),
                attachments = turn.attachments,
                messageId = turn.id,
            )
            retained++
        }
        if (retained > 0) {
            MeetingRepository.appendMessage(
                context = context,
                roomId = roomId,
                authorType = MeetingAuthorType.SYSTEM,
                authorProfile = null,
                authorName = "Meeting",
                content = "以上 $retained 条排队消息尚未执行，内容和附件已保留。请核对后重新发送需要继续的任务。",
            )
        }
    }

    private suspend fun recoverRoomState(
        context: Context,
        dao: MeetingDao,
        room: MeetingRoomEntity,
    ) {
        dao.streamActivityEvents(room.id).forEach { event ->
            val activity = MeetingStreamActivity.decode(event.payloadJson, "") ?: return@forEach
            if (activity.phase == MeetingStreamPhase.STREAMING && activity.eventType == event.type) {
                val message = dao.message(activity.messageId) ?: return@forEach
                MeetingRepository.recordStreamActivity(
                    context = context,
                    roomId = room.id,
                    profile = message.authorProfile.orEmpty(),
                    author = message.authorName,
                    isHost = JSONObject(event.payloadJson).optBoolean("is_host"),
                    taskId = message.taskId,
                    activity = activity.copy(phase = MeetingStreamPhase.INTERRUPTED, content = message.content),
                )
            }
        }
        dao.toolActivityEvents(room.id).groupBy { it.type }.values.forEach { history ->
            val event = history.last()
            val tool = MeetingToolActivity.decode(event.payloadJson)
            if (tool?.phase == MeetingToolPhase.RUNNING && tool.eventType == event.type) {
                val payload = JSONObject(event.payloadJson)
                val message = dao.message(tool.messageId)
                MeetingRepository.recordToolActivity(
                    context = context,
                    roomId = room.id,
                    profile = message?.authorProfile.orEmpty(),
                    author = message?.authorName.orEmpty(),
                    isHost = payload.optBoolean("is_host"),
                    taskId = message?.taskId,
                    activity = tool.copy(phase = MeetingToolPhase.INTERRUPTED),
                )
            }
        }
        dao.accessibilityWaitEvents(room.id).groupBy { it.type }.values.forEach { history ->
            val latest = JSONObject(history.last().payloadJson)
            if (latest.optString("phase") == AccessibilityWaitPhase.WAITING.wireValue) {
                MeetingRepository.recordAccessibilityWait(
                    context = context,
                    roomId = room.id,
                    profile = latest.optString("profile"),
                    author = latest.optString("author"),
                    runId = latest.optString("run_id"),
                    event = AgentEvent.AccessibilityWaiting(
                        latest.optInt("outage"),
                        AccessibilityWaitPhase.CANCELLED,
                    ),
                    taskId = history.last().taskId,
                )
            }
        }
        dao.unfinishedTasks(room.id).forEach { task ->
            MeetingRepository.updateTask(
                context = context,
                task = task,
                status = MeetingTaskStatus.FAILED,
                errorMessage = "应用进程中断，未自动重放可能产生外部副作用的任务",
            )
        }
        dao.workflowCheckpoints(room.id)
            .groupBy { event -> JSONObject(event.payloadJson).optString("run_id") }
            .filterKeys(String::isNotBlank)
            .forEach { (runId, checkpoints) ->
                val terminal = checkpoints.any { event ->
                    val body = JSONObject(event.payloadJson)
                    body.optString("stage_id") == "run" &&
                        body.optString("state") in TERMINAL_WORKFLOW_STATES
                }
                if (!terminal) {
                    MeetingRepository.appendEvent(
                        context = context,
                        roomId = room.id,
                        taskId = null,
                        type = "workflow_checkpoint:$runId:run:1:interrupted",
                        payload = JSONObject()
                            .put("run_id", runId)
                            .put("stage_id", "run")
                            .put("state", "interrupted")
                            .put("attempt", 1)
                            .put("retry", "user_required")
                            .put("committed_outputs_preserved", true),
                    )
                }
            }
        MeetingRepository.appendMessage(
            context = context,
            roomId = room.id,
            authorType = MeetingAuthorType.SYSTEM,
            authorProfile = null,
            authorName = "Meeting",
            content = "上一轮在应用退出时中断。为避免重复执行外部操作，本轮没有自动重放；请检查已有结果后明确再次发送。",
        )
        MeetingRepository.appendEvent(
            context = context,
            roomId = room.id,
            taskId = null,
            type = "interrupted_run_recovered",
            payload = JSONObject().put("retry", "user_required"),
        )
        dao.updateRoomStatus(room.id, MeetingRoomStatus.WAITING_FOR_USER, System.currentTimeMillis())
    }

    private suspend fun recoverPendingTurnInputs(context: Context) {
        val drafts = ConversationAttachmentDrafts.get(context)
        MeetingDatabase.get(context).meetingDao().pendingTurnEvents()
            .groupBy { it.roomId }
            .forEach { (room, events) ->
                if (MeetingRunCoordinator.isRunning(room)) return@forEach
                val turns = events.map { event ->
                    val payload = JSONObject(event.payloadJson)
                    QueuedMeetingTurn(
                        payload.getString("text"),
                        drafts.decode(payload.getString("attachments")),
                        event.type.removePrefix("pending_turn:"),
                    )
                }
                retainUnstartedTurns(context, room, turns)
            }
    }

    private val TERMINAL_WORKFLOW_STATES = setOf(
        "completed",
        "partial",
        "interrupted",
        "cancelled",
        "failed",
    )
}
