package io.github.mangi.nexo.fork.meeting

import android.content.Context
import androidx.room.withTransaction
import org.json.JSONObject
import androidx.room.RoomDatabase
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.data.repository.ConversationAttachments
import io.github.mangi.nexo.data.repository.ConversationAttachmentDrafts
import java.util.UUID
import org.json.JSONArray

internal data class MeetingStorage(val database: RoomDatabase, val dao: MeetingDao)

abstract class MeetingTranscriptStore<DB : RoomDatabase> internal constructor(
    private val databaseFor: (Context) -> DB,
    private val meetingDao: (DB) -> MeetingDao,
    private val toolText: (Context, MeetingToolActivity) -> String,
) {
    internal fun storage(context: Context): MeetingStorage {
        val db = databaseFor(context)
        return MeetingStorage(db, meetingDao(db))
    }

    /** A tool lifecycle updates one readable transcript position and a small typed journal. */
    suspend fun recordToolActivity(
        context: Context, roomId: String, profile: String, author: String,
        isHost: Boolean, taskId: String?, activity: MeetingToolActivity,
    ) {
        val tool = activity.durable()
        val (database, dao) = storage(context)
        database.withTransaction {
            val room = dao.room(roomId) ?: return@withTransaction
            val existing = dao.message(tool.messageId)
            if (existing != null && (existing.roomId != roomId || existing.authorProfile != profile ||
                    existing.authorType != MeetingAuthorType.SYSTEM)) return@withTransaction
            if ((existing == null || tool.phase == MeetingToolPhase.RUNNING) && room.status != MeetingRoomStatus.RUNNING) return@withTransaction
            val previous = dao.latestEvent(roomId, tool.eventType)?.let { MeetingToolActivity.decode(it.payloadJson) }
            if (previous == tool || previous?.phase?.terminal == true) return@withTransaction
            if (previous != null && previous.name != tool.name) return@withTransaction
            val content = toolText(context, tool)
            val now = System.currentTimeMillis()
            dao.insertMessage(existing?.copy(content = content) ?: MeetingMessageEntity(
                id = tool.messageId, roomId = roomId, sortIndex = dao.maxMessageSortIndex(roomId) + 1,
                authorType = MeetingAuthorType.SYSTEM, authorProfile = profile, authorName = author,
                content = content, taskId = taskId, createdAt = now,
            ))
            dao.insertEvent(MeetingEventEntity(roomId = roomId, taskId = taskId, type = tool.eventType,
                payloadJson = tool.encode(isHost), createdAt = now))
            dao.updateRoom(room.copy(updatedAt = now))
        }
    }

    /** Incremental text updates one row and one metadata record, rather than journaling every token. */
    suspend fun recordStreamActivity(
        context: Context, roomId: String, profile: String, author: String,
        isHost: Boolean, taskId: String?, activity: MeetingStreamActivity,
    ) {
        require(activity.kind != AgentEvent.AssistantBlockKind.TOOL_CALL)
        val (database, dao) = storage(context)
        database.withTransaction {
            val room = dao.room(roomId) ?: return@withTransaction
            if (dao.latestEvent(roomId, "stream_result:${activity.runId}") != null) return@withTransaction
            val patch = activity.patch
            val existing = if (patch == null) dao.message(activity.messageId) else dao.messageHeader(activity.messageId)
            if (existing != null && (existing.roomId != roomId || existing.authorProfile != profile ||
                    existing.authorType != MeetingAuthorType.SYSTEM)) return@withTransaction
            if ((existing == null || activity.phase == MeetingStreamPhase.STREAMING) && room.status != MeetingRoomStatus.RUNNING) return@withTransaction
            val event = dao.latestEvent(roomId, activity.eventType)
            val previous = event?.let { MeetingStreamActivity.decode(it.payloadJson, existing?.content.orEmpty()) }
            val revision = if (patch != null && previous != null) JSONObject(event.payloadJson).optString("revision") else null
            if (previous?.phase == MeetingStreamPhase.SETTLED || previous?.phase == MeetingStreamPhase.INTERRUPTED ||
                (patch == null && previous == activity) || (revision != null && revision == patch?.revision)) return@withTransaction
            val bounded = if (activity.content.length <= MeetingStreamActivity.MAX_PREVIEW_CHARS) activity
                else activity.copy(content = activity.content.take(MeetingStreamActivity.MAX_PREVIEW_CHARS), truncated = true)
            val now = System.currentTimeMillis()
            if (existing != null && revision != null && patch != null && patch.base == revision && bounded === activity) {
                val suffix = bounded.content.substring(patch.offset)
                if (suffix.isNotEmpty()) check(dao.appendStreamSuffix(roomId, bounded.messageId, suffix) == 1)
            } else dao.insertMessage(existing?.copy(content = bounded.content) ?: MeetingMessageEntity(
                id = bounded.messageId, roomId = roomId, sortIndex = dao.maxMessageSortIndex(roomId) + 1,
                authorType = MeetingAuthorType.SYSTEM, authorProfile = profile, authorName = author,
                content = bounded.content, taskId = taskId, createdAt = now,
            ))
            if (event == null) dao.insertEvent(MeetingEventEntity(roomId = roomId, taskId = taskId, type = bounded.eventType,
                payloadJson = bounded.encode(isHost), createdAt = now))
            else dao.updateEvent(event.copy(payloadJson = bounded.encode(isHost)))
            dao.updateRoom(room.copy(updatedAt = now))
        }
    }

    private fun matchesMediaReceipt(payload: String, tool: MeetingToolActivity): Boolean {
        val encoded = tool.encode(isHost = false)
        if (payload == encoded) return true
        val stored = MeetingToolActivity.decode(payload) ?: return false
        return JSONObject(payload).opt("is_host") == false && stored == MeetingToolActivity.decode(encoded)
    }

    /** Settlement and its artifact projection are committed together before the Runtime ACK. */
    suspend fun recordDirectMediaResult(context: Context, roomId: String, activity: MeetingToolActivity): Boolean {
        val tool = activity.durable()
        require(tool.phase.terminal)
        val (database, dao) = storage(context)
        return database.withTransaction {
            val room = dao.room(roomId) ?: return@withTransaction false
            dao.message(tool.messageId)?.let { existing ->
                val receipt = dao.latestEvent(roomId, tool.eventType)
                return@withTransaction existing.roomId == roomId && existing.authorType == MeetingAuthorType.SYSTEM &&
                    existing.authorProfile == null && existing.taskId == null && existing.content == tool.result.orEmpty() &&
                    receipt != null && receipt.taskId == null && matchesMediaReceipt(receipt.payloadJson, tool)
            }
            val now = System.currentTimeMillis()
            dao.insertMessage(MeetingMessageEntity(
                id = tool.messageId, roomId = roomId, sortIndex = dao.maxMessageSortIndex(roomId) + 1,
                authorType = MeetingAuthorType.SYSTEM, authorProfile = null, authorName = "直接媒体",
                content = tool.result.orEmpty(), taskId = null, createdAt = now,
            ))
            dao.insertEvent(MeetingEventEntity(roomId = roomId, taskId = null, type = tool.eventType,
                payloadJson = tool.encode(isHost = false), createdAt = now))
            dao.updateRoom(room.copy(updatedAt = now))
            true
        }
    }

    /** The caller has observed a private runtime result, even if no assistant message will commit. */
    suspend fun restrictMeetingTurn(context: Context, roomId: String, userMessageId: String) {
        val (db, dao) = storage(context)
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            db.withTransaction {
                val user = checkNotNull(dao.message(userMessageId)?.takeIf {
                    it.roomId == roomId && it.authorType == MeetingAuthorType.USER
                }) { "Missing originating meeting user message" }
                dao.recordOrigin(user, true, publicHistory = false, now = System.currentTimeMillis())
            }
        }
    }

    private suspend fun MeetingDao.recordOrigin(message: MeetingMessageEntity, restricted: Boolean?,
        publicHistory: Boolean, now: Long) {
        val type = "notebook_origin:${message.id}"
        val existing = latestEvent(message.roomId, type)
        if (existing != null && (restricted != true ||
                runCatching { JSONObject(existing.payloadJson).opt("on_device_only") }.getOrNull() == true)) return
        val payload = JSONObject().put("on_device_only", restricted ?: JSONObject.NULL)
        if (publicHistory && restricted == false) payload.put("public_history", true)
        if (existing == null) insertEvent(MeetingEventEntity(roomId = message.roomId, taskId = message.taskId,
            type = type, payloadJson = payload.toString(), createdAt = now))
        else updateEvent(existing.copy(payloadJson = payload.toString()))
    }

    suspend fun appendMessage(
        context: Context,
        roomId: String,
        authorType: String,
        authorProfile: String?,
        authorName: String,
        content: String,
        mentions: List<String> = emptyList(),
        taskId: String? = null,
        messageId: String = UUID.randomUUID().toString(),
        now: Long = System.currentTimeMillis(),
        streamRunId: String? = null,
        attachments: ConversationAttachments = ConversationAttachments(),
        onDeviceOnly: Boolean? = null,
    ): MeetingMessageEntity {
        val (database, dao) = storage(context)
        return database.withTransaction {
            checkNotNull(dao.room(roomId)) { "MEETING_NOT_FOUND" }
            suspend fun recordOrigin(message: MeetingMessageEntity) {
                if (authorType !in setOf(MeetingAuthorType.USER, MeetingAuthorType.HOST, MeetingAuthorType.AGENT)) return
                val restriction = if (authorType == MeetingAuthorType.USER)
                    onDeviceOnly == true || userRequiresLocalHistory(content) else onDeviceOnly
                dao.recordOrigin(message, restriction,
                    publicHistory = authorType == MeetingAuthorType.USER && onDeviceOnly == false, now = now)
            }
            suspend fun recordResult(message: MeetingMessageEntity) {
                recordOrigin(message)
                if (streamRunId != null) dao.insertEvent(MeetingEventEntity(roomId = roomId, taskId = taskId,
                    type = "stream_result:$streamRunId", payloadJson = JSONObject().put("message_id", message.id).toString(), createdAt = now))
            }
            if (authorType == MeetingAuthorType.USER) dao.message(messageId)?.let { user ->
                check(user.roomId == roomId && user.authorType == MeetingAuthorType.USER) { "Meeting message ID conflict" }
                recordOrigin(user)
                dao.clearPendingTurn(roomId, messageId)
                return@withTransaction user
            }
            if (streamRunId != null && authorType in setOf(MeetingAuthorType.AGENT, MeetingAuthorType.HOST)) {
                dao.latestEvent(roomId, "stream_result:$streamRunId")?.let { event ->
                    dao.message(JSONObject(event.payloadJson).getString("message_id"))?.let {
                        check(it.roomId == roomId && it.authorType == authorType && it.authorProfile == authorProfile) {
                            "Meeting stream result conflict"
                        }
                        if (onDeviceOnly == true) recordOrigin(it)
                        return@withTransaction it
                    }
                }
                val candidates = dao.streamActivityEvents(roomId).mapNotNull { event ->
                    val metadata = MeetingStreamActivity.decode(event.payloadJson, "")
                    if (metadata?.runId == streamRunId && metadata.kind == AgentEvent.AssistantBlockKind.TEXT &&
                        metadata.eventType == event.type) event to metadata else null
                }
                val candidate = candidates.maxWithOrNull(compareBy({ it.second.round }, { it.second.attempt }))
                val existing = candidate?.let { dao.message(it.second.messageId) }?.takeIf {
                    it.roomId == roomId && it.authorProfile == authorProfile && it.authorType == MeetingAuthorType.SYSTEM
                }
                if (candidate != null && existing != null) {
                    // Late stream saves cannot overwrite this promoted authoritative result.
                    val message = existing.copy(authorType = authorType, authorName = authorName, content = content,
                        mentionsJson = JSONArray(mentions.distinct()).toString(), taskId = taskId)
                    dao.insertMessage(message)
                    dao.updateEvent(candidate.first.copy(payloadJson = candidate.second.copy(phase = MeetingStreamPhase.SETTLED,
                        truncated = false).encode(authorType == MeetingAuthorType.HOST)))
                    dao.room(roomId)?.let { dao.updateRoom(it.copy(updatedAt = now)) }
                    recordResult(message)
                    return@withTransaction message
                }
            }
            check(dao.messageHeader(messageId) == null) { "Meeting message ID conflict" }
            val sortIndex = dao.maxMessageSortIndex(roomId) + 1
            val message = MeetingMessageEntity(
                id = messageId,
                roomId = roomId,
                sortIndex = sortIndex,
                authorType = authorType,
                authorProfile = authorProfile,
                authorName = authorName,
                content = content,
                mentionsJson = JSONArray(mentions.distinct()).toString(),
                taskId = taskId,
                createdAt = now,
            )
            dao.insertMessage(message)
            if (authorType == MeetingAuthorType.USER) dao.clearPendingTurn(roomId, messageId)
            if (!attachments.isEmpty) {
                require(authorType == MeetingAuthorType.USER) { "Only user messages accept attachments" }
                dao.insertEvent(MeetingEventEntity(roomId = roomId, taskId = taskId, type = "message_attachments:${message.id}",
                    payloadJson = ConversationAttachmentDrafts.get(context).encode(attachments), createdAt = now))
            }
            recordResult(message)
            dao.room(roomId)?.let { dao.updateRoom(it.copy(updatedAt = now)) }
            message
        }
    }

}
