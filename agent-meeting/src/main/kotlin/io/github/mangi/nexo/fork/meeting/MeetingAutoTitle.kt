package io.github.mangi.nexo.fork.meeting

import android.content.Context
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.ModelTitleGeneration
import io.github.mangi.nexo.core.AgentLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import androidx.room.withTransaction
import org.json.JSONObject
import java.util.UUID

internal const val TITLE_PLACEHOLDER_KEY = "system_title_placeholder"
private const val TITLE_ATTEMPT_EVENT = "room_auto_title_attempt"
private const val TITLE_APPLIED_EVENT = "room_auto_titled"

data class MeetingTitleCandidate(
    val attemptId: String,
    val expected: String,
    val reply: MeetingMessageEntity,
)

suspend fun MeetingStore<*>.claimAutomaticTitle(
    context: Context,
    roomId: String,
    userMessageId: String,
    eligibleReplyIds: Set<String>,
): MeetingTitleCandidate? {
    if (backupActive()) return null
    val (db, dao) = storage(context)
    return db.withTransaction {
        if (backupActive()) return@withTransaction null
        val room = dao.room(roomId) ?: return@withTransaction null
        if (room.archivedAt != null || dao.latestEvent(roomId, "room_renamed") != null ||
            dao.latestEvent(roomId, TITLE_ATTEMPT_EVENT) != null
        ) return@withTransaction null
        val created = dao.latestEvent(roomId, "room_created") ?: return@withTransaction null
        val expected = JSONObject(created.payloadJson).optString(TITLE_PLACEHOLDER_KEY)
        if (expected.isBlank() || room.title != expected) return@withTransaction null
        val user = dao.message(userMessageId)?.takeIf {
            it.roomId == roomId && it.authorType == MeetingAuthorType.USER
        } ?: return@withTransaction null
        val reply = dao.lastTitleReply(roomId, user.sortIndex)?.takeIf {
            it.id in eligibleReplyIds
        } ?: return@withTransaction null
        val attemptId = UUID.randomUUID().toString()
        dao.insertEvent(
            MeetingEventEntity(
                roomId = roomId,
                type = TITLE_ATTEMPT_EVENT,
                payloadJson = JSONObject().put("attempt_id", attemptId).toString(),
                createdAt = System.currentTimeMillis(),
            ),
        )
        MeetingTitleCandidate(attemptId, expected, reply)
    }
}

/** A rename to exactly the old placeholder still revokes automatic ownership. */
suspend fun MeetingStore<*>.applyAutomaticTitle(
    context: Context,
    roomId: String,
    candidate: MeetingTitleCandidate,
    title: String,
): Boolean {
    val sanitized = sanitizeTitle(title) ?: return false
    if (backupActive()) return false
    val (db, dao) = storage(context)
    return db.withTransaction {
        if (backupActive()) return@withTransaction false
        val room = dao.room(roomId) ?: return@withTransaction false
        if (room.archivedAt != null || room.title != candidate.expected || room.title == sanitized ||
            dao.latestEvent(roomId, "room_renamed") != null || dao.latestEvent(roomId, TITLE_APPLIED_EVENT) != null
        ) return@withTransaction false
        val attempt = dao.latestEvent(roomId, TITLE_ATTEMPT_EVENT) ?: return@withTransaction false
        if (JSONObject(attempt.payloadJson).optString("attempt_id") != candidate.attemptId) {
            return@withTransaction false
        }
        dao.updateRoom(room.copy(title = sanitized))
        dao.insertEvent(
            MeetingEventEntity(
                roomId = roomId,
                type = TITLE_APPLIED_EVENT,
                payloadJson = "{}",
                createdAt = System.currentTimeMillis(),
            ),
        )
        true
    }
}

internal class MeetingTitles(
    private val store: MeetingStore<*>,
    private val titleGenerator: ModelTitleGeneration<*>,
    private val logger: AgentLogger,
) {
    private val titleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun generate(
        app: Context, roomId: String, userMessageId: String, rawText: String, configs: Map<String, ModelConfig>,
    ) {
        titleScope.launch {
            try {
                val candidate = store.claimAutomaticTitle(app, roomId, userMessageId, configs.keys)
                    ?: return@launch
                val config = configs[candidate.reply.id] ?: return@launch
                val title = titleGenerator.generate(config, rawText, candidate.reply.content) ?: return@launch
                store.applyAutomaticTitle(app, roomId, candidate, title)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failure.rethrowMeetingControl()
                logger.warn("Meeting title generation failed: type=${failure.javaClass.simpleName}")
            }
        }
    }
}
