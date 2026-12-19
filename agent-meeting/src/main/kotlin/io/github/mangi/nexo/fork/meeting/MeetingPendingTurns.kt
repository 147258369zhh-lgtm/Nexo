package io.github.mangi.nexo.fork.meeting

import android.content.Context
import androidx.room.withTransaction
import org.json.JSONObject
import io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.nexo.data.repository.ConversationAttachmentDrafts
import io.github.mangi.nexo.data.repository.ConversationAttachments

data class QueuedMeetingTurn(
    val text: String,
    val attachments: ConversationAttachments,
    val id: String = java.util.UUID.randomUUID().toString(),
    val forceNewWorkflowRound: Boolean = false,
)

/** Save acceptance before the composer can clear input. Recovery never runs this work again. */
suspend fun MeetingStore<*>.persistPendingTurn(
    context: Context,
    roomId: String,
    turn: QueuedMeetingTurn,
): QueuedMeetingTurn {
    val drafts = ConversationAttachmentDrafts.get(context)
    val owned = turn.copy(attachments = drafts.materialize(turn.attachments))
    val (db, dao) = storage(context)
    db.withTransaction {
        checkNotNull(dao.room(roomId)) { "会议室不存在" }
        check(dao.messageHeader(turn.id) == null && dao.latestEvent(roomId, "pending_turn:${turn.id}") == null) {
            "Meeting message ID conflict"
        }
        appendEvent(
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

suspend fun MeetingStore<*>.forgetPendingTurn(context: Context, roomId: String, id: String) {
    val (db, dao) = storage(context)
    db.withTransaction { dao.clearPendingTurn(roomId, id) }
}

internal suspend fun MeetingDao.clearPendingTurn(roomId: String, id: String) {
    val type = "pending_turn:$id"
    deleteEventType(roomId, type)
    check(latestEvent(roomId, type) == null) { "Meeting input still pending" }
}

/** Stopped follow-ups remain visible with their attachments, but are never silently executed. */
suspend fun MeetingStore<*>.retainUnstartedTurns(
    context: Context,
    roomId: String,
    turns: List<QueuedMeetingTurn>,
) {
    if (turns.isEmpty()) return
    val (db, dao) = storage(context)
    db.withTransaction {
        if (dao.room(roomId) == null) return@withTransaction
        var retained = 0
        turns.forEach { turn ->
            val existing = dao.messageHeader(turn.id)
            if (existing != null) {
                check(existing.roomId == roomId && existing.authorType == MeetingAuthorType.USER) { "Meeting message ID conflict" }
                dao.clearPendingTurn(roomId, turn.id)
                return@forEach
            }
            appendMessage(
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
            appendMessage(
                context = context,
                roomId = roomId,
                authorType = MeetingAuthorType.SYSTEM,
                authorProfile = null,
                authorName = "Meeting",
                content = "以上 $retained 条排队消息尚未执行，内容和附件已保留。请核对后重新发送需要继续的任务。",
            )
        }
    }
}

internal suspend fun MeetingStore<*>.recoverPendingTurnInputs(
    context: Context,
    failures: MeetingRecoveryFailures,
) {
    val drafts = ConversationAttachmentDrafts.get(context)
    val dao = storage(context).dao
    dao.pendingTurnEvents().groupBy { it.roomId }.forEach { (room, events) ->
        if (running(room)) return@forEach
        val turns = events.mapNotNull { event ->
            // Leave corrupt rows available for repair without dropping other accepted inputs.
            failures.attempt {
                val id = event.type.removePrefix("pending_turn:").also { require(it.isNotBlank()) }
                val payload = JSONObject(event.payloadJson)
                val turn = QueuedMeetingTurn(
                    requireNotNull(payload.opt("text") as? String),
                    drafts.decode(requireNotNull(payload.opt("attachments") as? String)),
                    id,
                )
                dao.message(id)?.let { saved ->
                    check(saved.roomId == room && saved.authorType == MeetingAuthorType.USER &&
                        saved.content == AgentFileReferencePromptCodec.format(turn.text, turn.attachments.files.map { it.reference })) {
                        "Meeting pending message ID conflict"
                    }
                }
                turn
            }
        }
        failures.attempt { retainUnstartedTurns(context, room, turns) }
    }
}
