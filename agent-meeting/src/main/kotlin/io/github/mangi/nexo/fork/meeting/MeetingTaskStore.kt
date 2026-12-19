package io.github.mangi.nexo.fork.meeting

import android.content.Context
import androidx.room.withTransaction
import org.json.JSONObject
import java.util.UUID
import org.json.JSONArray

data class PlannedMeetingParticipant(
    val profileName: String, val displayName: String, val summary: String,
    val providerId: String, val modelId: String, val modelIdentity: String, val modelReason: String,
)
data class PlannedMeetingTask(val profileName: String, val instruction: String, val dependencies: List<String>)
data class CommittedMeetingPlan(val participants: List<MeetingParticipantEntity>, val tasks: List<MeetingTaskEntity>)

suspend fun MeetingStore<*>.createTask(
    context: Context,
    roomId: String,
    participantProfile: String,
    instruction: String,
    now: Long = System.currentTimeMillis(),
): MeetingTaskEntity {
    val task = MeetingTaskEntity(
        id = UUID.randomUUID().toString(),
        roomId = roomId,
        participantProfile = participantProfile,
        instruction = instruction,
        status = MeetingTaskStatus.QUEUED,
        createdAt = now,
        updatedAt = now,
    )
    val (db, dao) = storage(context)
    return db.withTransaction {
        checkNotNull(dao.room(roomId)) { "MEETING_NOT_FOUND" }
        dao.insertTask(task)
        appendEvent(context, roomId, task.id, "task_queued", JSONObject().put("participant", participantProfile), now)
        task
    }
}

suspend fun MeetingStore<*>.commitPlannedDispatch(context: Context, roomId: String, recruits: List<PlannedMeetingParticipant>, plans: List<PlannedMeetingTask>): CommittedMeetingPlan {
    val database = storage(context).database
    return database.withTransaction {
        val participants = createPlannedParticipants(context, roomId, recruits)
        val tasks = createPlannedTasks(context, roomId, plans)
        CommittedMeetingPlan(participants, tasks)
    }
}

suspend fun MeetingStore<*>.createPlannedTasks(context: Context, roomId: String, plans: List<PlannedMeetingTask>): List<MeetingTaskEntity> {
    val (database, dao) = storage(context)
    return database.withTransaction {
        requireNotNull(dao.room(roomId)) { "MEETING_NOT_FOUND" }
        val members = dao.participants(roomId)
        require(plans.map { it.profileName }.distinct().size == plans.size &&
            MeetingPlanScheduler.validDependencies(plans.associate { it.profileName to it.dependencies })) { "INVALID_PLAN_DEPENDENCIES" }
        require(plans.all { plan -> members.any { it.profileName == plan.profileName && it.enabled && !it.isHost } }) { "PARTICIPANT_UNAVAILABLE" }
        val now = System.currentTimeMillis()
        plans.map { plan ->
            val task = MeetingTaskEntity(id = UUID.randomUUID().toString(), roomId = roomId,
                participantProfile = plan.profileName, instruction = plan.instruction, status = MeetingTaskStatus.QUEUED,
                createdAt = now, updatedAt = now)
            dao.insertTask(task)
            dao.insertEvent(MeetingEventEntity(roomId = roomId, taskId = task.id, type = "task_queued",
                payloadJson = JSONObject().put("participant", plan.profileName).put("depends_on", JSONArray(plan.dependencies)).toString(), createdAt = now))
            task
        }
    }
}

suspend fun MeetingStore<*>.createHostTask(context: Context, roomId: String, profileName: String, instruction: String): MeetingTaskEntity {
    val (database, dao) = storage(context)
    return database.withTransaction {
        requireNotNull(dao.room(roomId)) { "MEETING_NOT_FOUND" }
        require(dao.participants(roomId).any { it.profileName == profileName && it.enabled && it.isHost }) { "HOST_UNAVAILABLE" }
        val now = System.currentTimeMillis()
        val task = MeetingTaskEntity(id = UUID.randomUUID().toString(), roomId = roomId,
            participantProfile = profileName, instruction = instruction, status = MeetingTaskStatus.QUEUED,
            createdAt = now, updatedAt = now)
        dao.insertTask(task)
        dao.insertEvent(MeetingEventEntity(roomId = roomId, taskId = task.id, type = "task_queued",
            payloadJson = JSONObject().put("participant", profileName).put("depends_on", JSONArray()).toString(), createdAt = now))
        task
    }
}

internal suspend fun MeetingStore<*>.addParticipant(
    context: Context,
    roomId: String,
    profileName: String,
    displayName: String,
    profileSummary: String,
    providerId: String? = null,
    modelId: String? = null,
): MeetingParticipantEntity {
    val normalizedProfile = profileName.trim().lowercase()
    require(Regex("[a-z0-9][a-z0-9_-]{1,47}").matches(normalizedProfile)) {
        "动态 Agent profile 名称无效"
    }
    val safeDisplayName = displayName.trim().take(80).ifBlank { normalizedProfile }
    val safeSummary = profileSummary.trim().take(2_000)
    val (database, dao) = storage(context)
    return database.withTransaction {
        requireNotNull(dao.room(roomId)) { "MEETING_NOT_FOUND" }
        val existing = dao.participants(roomId).firstOrNull { it.profileName == normalizedProfile }
        if (existing != null) return@withTransaction existing
        val participant = MeetingParticipantEntity(
            roomId = roomId,
            profileName = normalizedProfile,
            displayName = safeDisplayName,
            profileSummary = safeSummary,
            providerId = providerId?.takeIf(String::isNotBlank),
            modelId = modelId?.takeIf(String::isNotBlank),
            isHost = false,
            sortOrder = (dao.participants(roomId).maxOfOrNull { it.sortOrder } ?: 0) + 1,
            enabled = true,
        )
        dao.insertParticipants(listOf(participant))
        dao.insertEvent(
            MeetingEventEntity(
                roomId = roomId,
                type = "dynamic_agent_created",
                payloadJson = JSONObject()
                    .put("profile", normalizedProfile)
                    .put("displayName", safeDisplayName)
                    .toString(),
                createdAt = System.currentTimeMillis(),
            ),
        )
        participant
    }
}

/** Commit all planned recruits and their model decisions together, or none of them. */
suspend fun MeetingStore<*>.createPlannedParticipants(context: Context, roomId: String, drafts: List<PlannedMeetingParticipant>): List<MeetingParticipantEntity> {
    if (drafts.isEmpty()) return emptyList()
    val (db, dao) = storage(context)
    return db.withTransaction {
        requireNotNull(dao.room(roomId)) { "MEETING_NOT_FOUND" }
        val existing = dao.participants(roomId)
        val names = drafts.map { it.profileName.trim().lowercase() }
        require(names.distinct().size == names.size && names.all { name ->
            Regex("[a-z0-9][a-z0-9_-]{1,47}").matches(name) && existing.none { it.profileName.equals(name, true) }
        }) { "PARTICIPANT_NAME_CONFLICT" }
        val firstOrder = (existing.maxOfOrNull { it.sortOrder } ?: 0) + 1
        val created = drafts.mapIndexed { index, draft -> MeetingParticipantEntity(
            roomId = roomId, profileName = names[index], displayName = draft.displayName.trim().take(80).ifBlank { names[index] },
            profileSummary = draft.summary.trim().take(2_000), providerId = draft.providerId, modelId = draft.modelId,
            isHost = false, sortOrder = firstOrder + index, enabled = true,
        ) }
        dao.insertParticipants(created)
        created.zip(drafts).forEach { (participant, draft) ->
            val now = System.currentTimeMillis()
            dao.insertEvent(MeetingEventEntity(roomId = roomId, type = "dynamic_agent_created",
                payloadJson = JSONObject().put("profile", participant.profileName).put("displayName", participant.displayName).toString(), createdAt = now))
            dao.insertEvent(MeetingEventEntity(roomId = roomId, type = "participant_model_selected",
                payloadJson = JSONObject().put("profile", participant.profileName).put("provider_id", draft.providerId)
                    .put("model_id", draft.modelId).put("model_identity", draft.modelIdentity).put("reason", draft.modelReason).toString(), createdAt = now))
        }
        created
    }
}

suspend fun MeetingStore<*>.updateTask(
    context: Context,
    task: MeetingTaskEntity,
    status: String,
    resultMessageId: String? = task.resultMessageId,
    errorMessage: String? = task.errorMessage,
    now: Long = System.currentTimeMillis(),
) {
    val (database, dao) = storage(context)
    database.withTransaction {
        val current = checkNotNull(dao.taskInRoom(task.roomId, task.id)) { "MEETING_TASK_NOT_FOUND" }
        check(current.participantProfile == task.participantProfile) { "MEETING_TASK_OWNER_MISMATCH" }
        if (current.status in terminalTaskStates) {
            // Late failure/cancellation callbacks must never erase a committed result.
            check(status != MeetingTaskStatus.RUNNING && (status != MeetingTaskStatus.COMPLETED ||
                current.status == status && current.resultMessageId == resultMessageId)) { "MEETING_TASK_ALREADY_SETTLED" }
            return@withTransaction
        }
        if (status == MeetingTaskStatus.COMPLETED && resultMessageId != null) {
            val reply = dao.messageHeader(resultMessageId)
            check(reply != null && reply.roomId == task.roomId && reply.taskId == task.id) { "MEETING_RESULT_MISMATCH" }
        }
        check(dao.updateTask(current.copy(
            status = status,
            resultMessageId = resultMessageId,
            errorMessage = errorMessage,
            updatedAt = now,
        )) == 1)
        dao.insertEvent(MeetingEventEntity(
            roomId = task.roomId, taskId = task.id, type = "task_$status",
            payloadJson = JSONObject().put("participant", task.participantProfile).apply {
                errorMessage?.let { put("error", it.take(1_000)) }
            }.toString(), createdAt = now,
        ))
    }
}

private val terminalTaskStates = setOf(MeetingTaskStatus.COMPLETED, MeetingTaskStatus.CANCELLED, MeetingTaskStatus.FAILED)
