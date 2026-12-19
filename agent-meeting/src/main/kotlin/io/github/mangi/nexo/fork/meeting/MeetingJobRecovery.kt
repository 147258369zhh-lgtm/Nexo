package io.github.mangi.nexo.fork.meeting

import android.content.Context
import androidx.room.withTransaction
import org.json.JSONObject
import io.github.mangi.nexo.agent.accessibility.AccessibilityWaitPhase
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.fork.jobs.NexoJobKernel
import io.github.zhh_lgtm.nexo.kernel.api.JobDomain
import kotlinx.coroutines.sync.withLock

/** 将 Runtime 等待阶段呈现在原会议消息流；相同断线更新原位置，不挤出新对话。 */
suspend fun MeetingStore<*>.recordAccessibilityWait(
    context: Context,
    roomId: String,
    profile: String,
    author: String,
    runId: String,
    event: AgentEvent.AccessibilityWaiting,
    taskId: String? = null,
) {
    val (database, dao) = storage(context)
    database.withTransaction {
        val room = dao.room(roomId) ?: return@withTransaction
        if (event.phase == AccessibilityWaitPhase.WAITING && room.status != MeetingRoomStatus.RUNNING) return@withTransaction
        val messageId = "accessibility-$runId-${event.outage}"
        val type = "accessibility_wait:$messageId"
        val previousEvent = dao.latestEvent(roomId, type)
        val previous = previousEvent?.let { JSONObject(it.payloadJson).optString("phase") }
        if (previous == event.phase.wireValue || (previous != null && previous != "waiting")) return@withTransaction
        val existing = dao.message(messageId)
        if (existing != null && (existing.roomId != roomId || existing.authorProfile != profile ||
            existing.authorType != MeetingAuthorType.SYSTEM)) return@withTransaction
        val now = System.currentTimeMillis()
        val content = accessibilityText(context, event.phase)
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

suspend fun MeetingStore<*>.recoverInterruptedRooms(
    context: Context,
    jobKernel: NexoJobKernel,
): Int = lifecycleMutex.withLock {
    val (db, dao) = storage(context)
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
    val failures = MeetingRecoveryFailures()
    recoverableById.values.forEach { room ->
        if (running(room.id)) return@forEach
        failures.attempt {
            val restored = db.withTransaction {
                val current = dao.room(room.id) ?: return@withTransaction false
                recoverRoomState(context, dao, current)
                true
            }
            if (restored) recovered++
        }
    }
    recoverPendingTurnInputs(context, failures)
    failures.throwIfAny()
    recovered
}

/** Each independent transaction can complete, even if a different room contains a damaged row. */
internal class MeetingRecoveryFailures {
    private val failures = mutableListOf<Exception>()

    suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (failure: Exception) {
        if (failure is kotlinx.coroutines.CancellationException || failure is InterruptedException ||
            failure is io.github.zhh_lgtm.nexo.run.RunStopSignal) throw failure
        failures += failure
        null
    }

    fun throwIfAny() {
        if (failures.isNotEmpty()) {
            throw IllegalStateException("Meeting recovery incomplete").also { error ->
                failures.forEach(error::addSuppressed)
            }
        }
    }
}

private suspend fun MeetingStore<*>.recoverRoomState(
    context: Context,
    dao: MeetingDao,
    room: MeetingRoomEntity,
) {
    dao.streamActivityEvents(room.id).forEach { event ->
        val activity = MeetingStreamActivity.decode(event.payloadJson, "") ?: return@forEach
        if (activity.phase == MeetingStreamPhase.STREAMING && activity.eventType == event.type) {
            val message = dao.message(activity.messageId) ?: return@forEach
            recordStreamActivity(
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
            recordToolActivity(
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
            recordAccessibilityWait(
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
        updateTask(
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
                appendEvent(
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
    appendMessage(
        context = context,
        roomId = room.id,
        authorType = MeetingAuthorType.SYSTEM,
        authorProfile = null,
        authorName = "Meeting",
        content = "上一轮在应用退出时中断。为避免重复执行外部操作，本轮没有自动重放；请检查已有结果后明确再次发送。",
    )
    appendEvent(
        context = context,
        roomId = room.id,
        taskId = null,
        type = "interrupted_run_recovered",
        payload = JSONObject().put("retry", "user_required"),
    )
    check(dao.updateRoomStatus(room.id, MeetingRoomStatus.WAITING_FOR_USER, System.currentTimeMillis()) == 1)
}

private val TERMINAL_WORKFLOW_STATES = setOf(
    "completed",
    "partial",
    "interrupted",
    "cancelled",
    "failed",
)
