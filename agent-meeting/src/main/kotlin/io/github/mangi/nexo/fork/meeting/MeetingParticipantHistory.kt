package io.github.mangi.nexo.fork.meeting

import android.content.Context
import androidx.room.withTransaction
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.ConversationMessage

internal suspend fun MeetingDao.historyVisibility(roomId: String) =
    MeetingHistoryVisibility(runtimeMessages(roomId), messageOriginEvents(roomId))

suspend fun MeetingStore<*>.shareableMeetingMessages(
    context: Context,
    roomId: String,
    messages: List<MeetingMessageEntity>,
): List<MeetingMessageEntity> {
    val (db, dao) = storage(context)
    return db.withTransaction { dao.historyVisibility(roomId).shareable(messages) }
}

private data class HistoryInput(
    val messages: List<MeetingMessageEntity>,
    val compacted: List<ConversationMessage>,
    val attachmentEvents: List<MeetingEventEntity>,
)

suspend fun MeetingStore<*>.participantHistory(
    context: Context,
    roomId: String,
    profileName: String,
    messages: List<MeetingMessageEntity>,
    isHost: Boolean = true,
    includeOnDeviceHistory: Boolean = true,
    imageCache: MutableMap<Pair<String, String>, String?> = mutableMapOf(),
): List<ConversationMessage> {
    val (db, dao) = storage(context)
    val input = db.withTransaction {
        val requested = messages.filter { it.roomId == roomId }
        val requestedIds = requested.mapTo(HashSet()) { it.id }
        val visibility = if (includeOnDeviceHistory) null else dao.historyVisibility(roomId)
        val visible = visibility?.shareable(requested) ?: requested
        val checkpoint = dao.participantContext(roomId, profileName)?.takeIf { saved ->
            val through = saved.lastMessageSortIndex
            // The cut can precede a late private result in the same round.
            visible.any { it.sortIndex == through } && visibility?.canShareCheckpoint(through, requestedIds) != false
        }
        val compacted = checkpoint?.let { saved ->
            runCatching { AgentContextSnapshot.decode(saved.snapshotJson)?.messages }.getOrNull()?.takeIf { rows ->
                includeOnDeviceHistory || rows.none { it.onDeviceOnly == true }
            }
        }
        val appended = if (compacted == null) visible else visible.filter { it.sortIndex > checkNotNull(checkpoint).lastMessageSortIndex }
        val eventTypes = appended.filter { MeetingContextHistory.canReadUserMessage(it, profileName, isHost) }
            .map { "message_attachments:${it.id}" }
        // Stay below the bind-variable limit on older Android SQLite builds.
        val events = eventTypes.chunked(900).flatMap { dao.historyAttachmentEvents(roomId, it) }
        HistoryInput(appended, compacted.orEmpty(), events)
    }
    return input.compacted + MeetingContextHistory.forParticipant(input.messages, profileName,
        decodeMessageAttachments(context, input.attachmentEvents), isHost, imageCache)
}

suspend fun MeetingStore<*>.saveParticipantContext(
    context: Context,
    roomId: String,
    profileName: String,
    snapshot: AgentContextSnapshot?,
    lastMessageSortIndex: Int,
    now: Long = System.currentTimeMillis(),
    includeOnDeviceHistory: Boolean = true,
) {
    snapshot ?: return
    val (db, dao) = storage(context)
    db.withTransaction {
        if (dao.room(roomId) == null) return@withTransaction
        if (!includeOnDeviceHistory) {
            val visibility = dao.historyVisibility(roomId)
            val roundStart = visibility.messages.lastOrNull {
                it.sortIndex <= lastMessageSortIndex && it.authorType == MeetingAuthorType.USER
            }?.sortIndex ?: lastMessageSortIndex
            // Keep the last full checkpoint. A public-only prompt omitted earlier private input.
            if (visibility.firstWithheldIndex?.let { it < roundStart } == true) return@withTransaction
        }
        dao.upsertParticipantContext(MeetingParticipantContextEntity(
            roomId, profileName, snapshot.encode(), lastMessageSortIndex, now))
    }
}
