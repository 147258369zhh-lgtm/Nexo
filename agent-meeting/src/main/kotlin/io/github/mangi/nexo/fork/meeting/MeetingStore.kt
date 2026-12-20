package io.github.mangi.nexo.fork.meeting

import android.content.Context
import androidx.room.withTransaction
import org.json.JSONObject
import androidx.room.RoomDatabase
import io.github.mangi.nexo.agent.accessibility.AccessibilityWaitPhase
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.repository.ConversationDraftRepository
import io.github.mangi.nexo.data.repository.ConversationAttachmentDrafts
import io.github.mangi.nexo.data.repository.ConversationAttachments
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import org.json.JSONArray

/** Database identity and host-only resource lookups are supplied by the application. */
abstract class MeetingStore<DB : RoomDatabase>(
    databaseFor: (Context) -> DB,
    meetingDao: (DB) -> MeetingDao,
    internal val running: (String) -> Boolean,
    internal val backupActive: () -> Boolean,
    internal val sanitizeTitle: (String) -> String?,
    internal val accessibilityText: (Context, AccessibilityWaitPhase) -> String,
    toolText: (Context, MeetingToolActivity) -> String,
) : MeetingTranscriptStore<DB>(databaseFor, meetingDao, toolText) {
    val lifecycleMutex = Mutex()
    val timelineWindow = MeetingTimelineWindow(this)

    fun rooms(context: Context): Flow<List<MeetingRoomSummaryRow>> =
        storage(context).dao.roomSummariesFlow()

    suspend fun hostOverride(context: Context, roomId: String): MeetingHostOverride? =
        storage(context).dao.latestEvent(roomId, "room_created")?.let { event ->
            MeetingHostOverride.decode(JSONObject(event.payloadJson).optJSONObject("host_override"))
        }

    suspend fun blindComparison(context: Context, roomId: String): Boolean? =
        storage(context).dao.latestEvent(roomId, "room_created")?.let { event ->
            val payload = JSONObject(event.payloadJson)
            if (payload.has("blind_comparison") && !payload.isNull("blind_comparison"))
                payload.getBoolean("blind_comparison") else null
        }

    suspend fun firstActiveRoomId(context: Context): String? =
        storage(context).dao.firstActiveRoomId()

    fun room(context: Context, roomId: String): Flow<MeetingRoomEntity?> =
        storage(context).dao.roomFlow(roomId)

    suspend fun runtimeSnapshot(context: Context, roomId: String): MeetingRoomSnapshot? {
        val (db, dao) = storage(context)
        return db.withTransaction {
            val room = dao.room(roomId) ?: return@withTransaction null
            MeetingRoomSnapshot(room, dao.participants(roomId), dao.runtimeMessages(roomId), emptyList())
        }
    }

    fun snapshot(context: Context, roomId: String): Flow<MeetingRoomSnapshot?> {
        val (db, dao) = storage(context)
        // Message text and its stream/tool metadata must come from the same committed state.
        return kotlinx.coroutines.flow.flow {
            var cachedAttachmentEvents: List<MeetingEventEntity> = emptyList()
            var cachedAttachments: Map<String, ConversationAttachments> = emptyMap()
            db.invalidationTracker.createFlow("meeting_rooms", "meeting_participants", "meeting_messages", "meeting_tasks", "meeting_events")
            .collect {
                val snapshot = db.withTransaction {
                    val room = dao.room(roomId) ?: return@withTransaction null
                    val timelineEvents = dao.timelineEvents(roomId)
                    val attachmentEvents = timelineEvents.filter { it.type.startsWith("message_attachments:") }
                    if (attachmentEvents != cachedAttachmentEvents) {
                        cachedAttachments = decodeMessageAttachments(context, attachmentEvents)
                        cachedAttachmentEvents = attachmentEvents
                    }
                    MeetingRoomSnapshot(
                        room = room,
                        participants = dao.participants(roomId),
                        messages = dao.messages(roomId),
                        tasks = dao.tasks(roomId),
                        timelineEvents = timelineEvents,
                        messageAttachments = cachedAttachments,
                    )
                }
                emit(snapshot)
            }
        }.distinctUntilChanged().flowOn(Dispatchers.IO)
    }

    suspend fun createRoom(
        context: Context,
        title: String,
        host: MeetingParticipantDraft,
        participants: List<MeetingParticipantDraft>,
        now: Long = System.currentTimeMillis(),
        templateId: String? = null,
        templateVersion: Int = 1,
        hostOverride: MeetingHostOverride? = null,
        systemSuppliedTitle: Boolean = false,
        blindComparison: Boolean? = null,
    ): String {
        require(title.isNotBlank()) { "会议室名称不能为空" }
        require(host.profileName.isNotBlank()) { "主持人不能为空" }
        require(hostOverride?.validate() != false) { "临时主持名称或职责无效" }
        val workflow = templateId?.let { id ->
            requireNotNull(MeetingWorkflowCatalog.find(id)) { "会议用途不可用" }
                .also { require(it.version == templateVersion) { "会议用途版本已变化，请重新选择" } }
        }
        val roomId = UUID.randomUUID().toString()
        val normalizedParticipants = buildList {
            add(host.copy(isHost = true))
            participants
                .filter { it.profileName.isNotBlank() && it.profileName != host.profileName }
                .forEach { add(it.copy(isHost = false)) }
        }.distinctBy { it.profileName }
        require(blindComparison != true || (normalizedParticipants.size >= 3 && templateId == null)) { "盲比需要至少两位协作者且不能选择会议用途" }
        val (database, dao) = storage(context)
        database.withTransaction {
            dao.insertRoom(
                MeetingRoomEntity(
                    id = roomId,
                    title = title.trim(),
                    hostProfile = host.profileName,
                    status = MeetingRoomStatus.IDLE,
                    createdAt = now,
                    updatedAt = now,
                    workflowSnapshotJson = workflow?.encode(),
                ),
            )
            dao.insertParticipants(
                normalizedParticipants.mapIndexed { index, draft ->
                    MeetingParticipantEntity(
                        roomId = roomId,
                        profileName = draft.profileName,
                        displayName = draft.displayName.trim().ifBlank { draft.profileName },
                        profileSummary = draft.profileSummary.trim(),
                        providerId = draft.providerId?.trim()?.takeIf(String::isNotEmpty),
                        modelId = draft.modelId?.trim()?.takeIf(String::isNotEmpty),
                        isHost = index == 0,
                        sortOrder = index,
                        enabled = true,
                    )
                },
            )
            dao.insertEvent(
                MeetingEventEntity(
                    roomId = roomId,
                    type = "room_created",
                    payloadJson = JSONObject()
                        .put("host", host.profileName)
                        .put("participants", JSONArray(normalizedParticipants.map { it.profileName }))
                        .apply {
                            hostOverride?.let { put("host_override", it.encode()) }
                            blindComparison?.let { put("blind_comparison", it) }
                            if (systemSuppliedTitle) put(TITLE_PLACEHOLDER_KEY, title.trim())
                        }
                        .toString(),
                    createdAt = now,
                ),
            )
        }
        return roomId
    }

    suspend fun requestNewWorkflowRound(
        context: Context,
        roomId: String,
        now: Long = System.currentTimeMillis(),
    ) = resetWorkflow(context, roomId, now)

    suspend fun updateRoomConfiguration(
        context: Context,
        roomId: String,
        spec: MeetingRoomEditSpec,
        now: Long = System.currentTimeMillis(),
    ) = applyRoomConfiguration(context, roomId, spec, now)

    suspend fun notebookOnDeviceOnly(context: Context, roomId: String, savedText: String): Boolean? {
        if (savedText.lastOrNull()?.isHighSurrogate() == true) return null
        val (database, dao) = storage(context)
        return database.withTransaction {
            val id = dao.notebookHostMatches(roomId, savedText, savedText.length == 250_000).singleOrNull()
                ?: return@withTransaction null
            dao.historyVisibility(roomId).notebookRestriction(id)
        }
    }

    suspend fun createDynamicParticipant(
        context: Context,
        roomId: String,
        profileName: String,
        displayName: String,
        profileSummary: String,
        providerId: String? = null,
        modelId: String? = null,
    ): MeetingParticipantEntity = addParticipant(context, roomId, profileName, displayName, profileSummary, providerId, modelId)

    suspend fun setRoomStatus(
        context: Context,
        roomId: String,
        status: String,
        now: Long = System.currentTimeMillis(),
    ) {
        val (db, dao) = storage(context)
        db.withTransaction {
            if (dao.room(roomId) == null) return@withTransaction
            check(dao.updateRoomStatus(roomId, status, now) == 1)
            appendEvent(context, roomId, null, "room_$status", JSONObject(), now)
        }
    }

    suspend fun renameRoom(
        context: Context,
        roomId: String,
        title: String,
        now: Long = System.currentTimeMillis(),
    ) {
        val normalized = title.trim()
        if (normalized.isEmpty()) return
        val (database, dao) = storage(context)
        database.withTransaction {
            val room = dao.room(roomId) ?: return@withTransaction
            dao.updateRoom(room.copy(title = normalized.take(120), updatedAt = now))
            dao.insertEvent(
                MeetingEventEntity(
                    roomId = roomId,
                    type = "room_renamed",
                    payloadJson = JSONObject().put("title", normalized.take(120)).toString(),
                    createdAt = now,
                ),
            )
        }
    }

    suspend fun setRoomArchived(
        context: Context,
        roomId: String,
        archived: Boolean,
        now: Long = System.currentTimeMillis(),
    ) {
        val (database, dao) = storage(context)
        database.withTransaction {
            val room = dao.room(roomId) ?: return@withTransaction
            require(!archived || room.status != MeetingRoomStatus.RUNNING) {
                "会议室运行结束后才能归档"
            }
            val archivedAt = if (archived) now else null
            if (room.archivedAt == archivedAt) return@withTransaction
            dao.updateRoom(room.copy(archivedAt = archivedAt, updatedAt = now))
            dao.insertEvent(
                MeetingEventEntity(
                    roomId = roomId,
                    type = if (archived) "room_archived" else "room_restored",
                    payloadJson = JSONObject()
                        .put("archivedAt", archivedAt)
                        .toString(),
                    createdAt = now,
                ),
            )
        }
    }

    suspend fun setRoomPinned(
        context: Context,
        roomId: String,
        pinned: Boolean,
        now: Long = System.currentTimeMillis(),
    ) {
        val (database, dao) = storage(context)
        database.withTransaction {
            val room = dao.room(roomId) ?: return@withTransaction
            if ((room.pinnedAt != null) == pinned) return@withTransaction
            val pinnedAt = if (pinned) now else null
            if (room.pinnedAt == pinnedAt) return@withTransaction
            dao.updateRoom(room.copy(pinnedAt = pinnedAt, updatedAt = now))
            dao.insertEvent(
                MeetingEventEntity(
                    roomId = roomId,
                    type = if (pinned) "room_pinned" else "room_unpinned",
                    payloadJson = JSONObject().put("pinnedAt", pinnedAt).toString(),
                    createdAt = now,
                ),
            )
        }
    }

    suspend fun setRoomContextWindowOverride(
        context: Context,
        roomId: String,
        contextWindow: Int?,
        now: Long = System.currentTimeMillis(),
    ) {
        require(contextWindow == null || contextWindow in 1_024..16_000_000) {
            "CONTEXT_WINDOW_INVALID"
        }
        val (database, dao) = storage(context)
        database.withTransaction {
            val room = dao.room(roomId) ?: throw IllegalArgumentException("MEETING_NOT_FOUND")
            dao.updateRoom(room.copy(contextWindowOverride = contextWindow, updatedAt = now))
            dao.insertEvent(
                MeetingEventEntity(
                    roomId = roomId,
                    type = "room_context_window_changed",
                    payloadJson = org.json.JSONObject().put("contextWindow", contextWindow).toString(),
                    createdAt = now,
                ),
            )
        }
    }

    suspend fun roomCompactionBinding(context: Context, roomId: String): io.github.mangi.nexo.data.model.ModelRoleBinding? =
        storage(context).dao.room(roomId)?.let { room ->
            room.compactionModelId?.let { modelId ->
                io.github.mangi.nexo.data.model.ModelRoleBinding(
                    modelId = modelId,
                    providerId = room.compactionProviderId,
                )
            }
        }

    suspend fun setRoomCompactionBinding(
        context: Context,
        roomId: String,
        binding: io.github.mangi.nexo.data.model.ModelRoleBinding?,
        now: Long = System.currentTimeMillis(),
    ) {
        val (database, dao) = storage(context)
        database.withTransaction {
            val room = dao.room(roomId) ?: throw IllegalArgumentException("MEETING_NOT_FOUND")
            dao.updateRoom(room.copy(
                compactionModelId = binding?.modelId,
                compactionProviderId = binding?.providerId,
                updatedAt = now,
            ))
            dao.insertEvent(
                MeetingEventEntity(
                    roomId = roomId,
                    type = "room_compaction_model_changed",
                    payloadJson = org.json.JSONObject()
                        .put("modelId", binding?.modelId ?: org.json.JSONObject.NULL)
                        .put("providerId", binding?.providerId ?: org.json.JSONObject.NULL)
                        .toString(),
                    createdAt = now,
                ),
            )
        }
    }

    suspend fun appendEvent(
        context: Context,
        roomId: String,
        taskId: String?,
        type: String,
        payload: JSONObject,
        now: Long = System.currentTimeMillis(),
    ) {
        val (db, dao) = storage(context)
        db.withTransaction {
            checkNotNull(dao.room(roomId)) { "MEETING_NOT_FOUND" }
            dao.insertEvent(MeetingEventEntity(roomId = roomId, taskId = taskId,
                type = type, payloadJson = payload.toString(), createdAt = now))
        }
    }

    suspend fun deleteRoom(context: Context, roomId: String) {
        val (database, dao) = storage(context)
        database.withTransaction {
            dao.deleteMessages(roomId)
            dao.deleteTasks(roomId)
            dao.deleteEvents(roomId)
            dao.deleteParticipantContexts(roomId)
            dao.deleteParticipants(roomId)
            dao.deleteRoom(roomId)
        }
        val subject = ConversationSubject.meeting(roomId)
        val text = ConversationDraftRepository.get(context).remove(subject)
        val attachments = ConversationAttachmentDrafts.get(context).remove(subject)
        kotlinx.coroutines.awaitAll(text, attachments)
    }

    fun attachmentChanges(context: Context, roomId: String): Flow<Map<String, ConversationAttachments>> =
        storage(context).dao.attachmentEventsFlow(roomId)
            .distinctUntilChanged().map { decodeMessageAttachments(context, it) }.flowOn(Dispatchers.IO)

    fun decodeMessageAttachments(context: Context, events: List<MeetingEventEntity>): Map<String, ConversationAttachments> =
        events.filter { it.type.startsWith("message_attachments:") }.groupBy { it.type.removePrefix("message_attachments:") }
            .mapNotNull { (id, records) ->
                try {
                    id to ConversationAttachmentDrafts.get(context).decode(records.maxBy { it.id }.payloadJson)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null // A missing historical attachment does not invalidate the remaining transcript.
                }
            }.toMap()

}
