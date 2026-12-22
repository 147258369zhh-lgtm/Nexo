package io.github.mangi.nexo.fork.meeting

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface MeetingDao {
    @Query("SELECT r.id, r.title, r.archived_at AS archivedAt, " +
        "(SELECT COUNT(*) FROM meeting_messages WHERE room_id = r.id) AS messageCount, " +
        "COALESCE((SELECT substr(content, 1, 240) FROM meeting_messages WHERE room_id = r.id ORDER BY sort_index DESC LIMIT 1), '') AS preview " +
        "FROM meeting_rooms r WHERE r.archived_at IS NOT NULL AND " +
        "(:before IS NULL OR r.archived_at < :before OR (:includeSameTime AND r.archived_at = :before AND r.id > :afterId)) AND " +
        "(:query = '' OR instr(lower(r.title), lower(:query)) > 0 OR EXISTS(" +
        "SELECT 1 FROM meeting_messages WHERE room_id = r.id AND instr(lower(content), lower(:query)) > 0)) " +
        "ORDER BY r.archived_at DESC, r.id LIMIT :limit")
    suspend fun archivedPage(before: Long?, afterId: String, includeSameTime: Boolean, query: String, limit: Int): List<ArchivedMeetingRow>

    @Query("SELECT * FROM meeting_rooms ORDER BY (pinned_at IS NULL), pinned_at DESC, updated_at DESC")
    fun roomsFlow(): Flow<List<MeetingRoomEntity>>

    @Query("SELECT id FROM meeting_rooms WHERE archived_at IS NULL " +
        "ORDER BY (pinned_at IS NULL), pinned_at DESC, updated_at DESC LIMIT 1")
    suspend fun firstActiveRoomId(): String?

    @Query(
        "SELECT meeting_rooms.id, meeting_rooms.title, meeting_rooms.host_profile, " +
            "meeting_rooms.status, meeting_rooms.created_at, meeting_rooms.updated_at, " +
            "meeting_rooms.archived_at, meeting_rooms.pinned_at, meeting_rooms.context_window_override, " +
            "COUNT(meeting_participants.profile_name) AS participant_count " +
            "FROM meeting_rooms LEFT JOIN meeting_participants " +
            "ON meeting_participants.room_id = meeting_rooms.id AND meeting_participants.enabled = 1 " +
            "GROUP BY meeting_rooms.id ORDER BY (meeting_rooms.pinned_at IS NULL), meeting_rooms.pinned_at DESC, meeting_rooms.updated_at DESC"
    )
    fun roomSummariesFlow(): Flow<List<MeetingRoomSummaryRow>>

    @Query("SELECT * FROM meeting_rooms WHERE id = :roomId")
    fun roomFlow(roomId: String): Flow<MeetingRoomEntity?>

    @Query("SELECT * FROM meeting_rooms WHERE id = :roomId")
    suspend fun room(roomId: String): MeetingRoomEntity?

    @Query(
        "SELECT * FROM meeting_rooms WHERE status = 'running' OR id IN (" +
            "SELECT room_id FROM meeting_tasks " +
            "WHERE status NOT IN ('completed', 'failed', 'cancelled')) " +
            "ORDER BY updated_at, id",
    )
    suspend fun recoverableRooms(): List<MeetingRoomEntity>

    @Query(
        "SELECT * FROM meeting_tasks WHERE room_id = :roomId " +
            "AND status NOT IN ('completed', 'failed', 'cancelled') ORDER BY created_at, id",
    )
    suspend fun unfinishedTasks(roomId: String): List<MeetingTaskEntity>

    // The room UI still shows disabled agents so their process and history remain inspectable.
    // Dispatch queries filter enabled participants separately.
    @Query("SELECT * FROM meeting_participants WHERE room_id = :roomId ORDER BY is_host DESC, sort_order ASC")
    fun participantsFlow(roomId: String): Flow<List<MeetingParticipantEntity>>

    @Query("SELECT * FROM meeting_participants WHERE room_id = :roomId ORDER BY is_host DESC, sort_order ASC")
    suspend fun participants(roomId: String): List<MeetingParticipantEntity>

    @Query("SELECT * FROM meeting_messages WHERE room_id = :roomId ORDER BY sort_index ASC")
    fun messagesFlow(roomId: String): Flow<List<MeetingMessageEntity>>

    @Query("SELECT * FROM meeting_messages WHERE room_id = :roomId ORDER BY sort_index ASC")
    suspend fun messages(roomId: String): List<MeetingMessageEntity>

    // Retain all IDs and round boundaries for privacy checks and saved-context cursors.
    // A progress trace is never model history and can be hundreds of KiB per round.
    @Query("SELECT id, room_id, sort_index, author_type, author_profile, author_name, " +
        "CASE WHEN author_type = 'system' THEN '' ELSE content END AS content, " +
        "mentions_json, task_id, created_at FROM meeting_messages WHERE room_id = :roomId ORDER BY sort_index ASC")
    suspend fun runtimeMessages(roomId: String): List<MeetingMessageEntity>

    @Query("SELECT * FROM meeting_messages WHERE room_id = :roomId AND author_type = 'user' ORDER BY sort_index DESC LIMIT 1")
    suspend fun latestUser(roomId: String): MeetingMessageEntity?

    @Query("SELECT sort_index AS position, CASE WHEN :live AND author_type = 'system' AND id GLOB 'meeting-stream-*' " +
        "THEN MIN(length(content), :preview) ELSE length(content) END AS chars FROM meeting_messages " +
        "WHERE room_id = :roomId AND sort_index < :before ORDER BY sort_index DESC LIMIT :pageSize")
    suspend fun pageSizes(roomId: String, before: Int, pageSize: Int, live: Boolean, preview: Int): List<MeetingRowSize>

    @Query("SELECT sort_index AS position, CASE WHEN :live AND author_type = 'system' AND id GLOB 'meeting-stream-*' " +
        "THEN MIN(length(content), :preview) ELSE length(content) END AS chars FROM meeting_messages " +
        "WHERE room_id = :roomId AND sort_index >= :anchor ORDER BY sort_index ASC LIMIT :pageSize")
    suspend fun nextPageSizes(roomId: String, anchor: Int, pageSize: Int, live: Boolean, preview: Int): List<MeetingRowSize>

    @Query("SELECT * FROM meeting_messages WHERE room_id = :roomId AND author_type = 'host' " +
        "AND sort_index > :after ORDER BY sort_index DESC LIMIT 1")
    suspend fun latestSummary(roomId: String, after: Int): MeetingMessageEntity?

    @Query("SELECT id, room_id, sort_index, author_type, author_profile, author_name, " +
        "CASE WHEN :live AND author_type = 'system' AND id GLOB 'meeting-stream-*' AND length(content) > :preview " +
        "THEN substr(content, 1, :preview) || '…' ELSE content END AS content, " +
        "mentions_json, task_id, created_at FROM meeting_messages WHERE room_id = :roomId " +
        "AND sort_index BETWEEN :start AND :endIndex ORDER BY sort_index ASC")
    suspend fun visibleMessages(roomId: String, start: Int, endIndex: Int, live: Boolean, preview: Int): List<MeetingMessageEntity>

    @Query("SELECT * FROM meeting_events WHERE room_id = :roomId AND id IN (" +
        "SELECT MAX(id) FROM meeting_events WHERE room_id = :roomId AND (" +
        "((type GLOB 'stream_activity:*' OR type GLOB 'tool_activity:*' OR type GLOB 'message_attachments:*' OR type GLOB 'accessibility_wait:*') " +
        "AND substr(type, instr(type, ':') + 1) IN (SELECT id FROM meeting_messages WHERE room_id = :roomId AND sort_index BETWEEN :start AND :endIndex)) " +
        "OR (type GLOB 'approval_wait:*' AND created_at >= :roundTime) " +
        "OR (type GLOB 'accessibility_wait:*' AND created_at >= :roundTime) " +
        "OR type GLOB 'workflow_checkpoint:*' OR type IN ('workflow_template_changed', 'workflow_round_reset')) " +
        "GROUP BY type) ORDER BY id")
    suspend fun visibleEvents(roomId: String, start: Int, endIndex: Int, roundTime: Long): List<MeetingEventEntity>

    @Query("SELECT * FROM meeting_tasks WHERE room_id = :roomId AND created_at >= :roundTime ORDER BY created_at ASC")
    suspend fun visibleTasks(roomId: String, roundTime: Long): List<MeetingTaskEntity>

    @Query("SELECT * FROM meeting_events WHERE room_id = :roomId AND type GLOB 'message_attachments:*' ORDER BY id")
    fun attachmentEventsFlow(roomId: String): Flow<List<MeetingEventEntity>>

    @Query("SELECT * FROM meeting_messages WHERE id = :messageId")
    suspend fun message(messageId: String): MeetingMessageEntity?

    @Query("SELECT id, room_id, sort_index, author_type, author_profile, author_name, '' AS content, " +
        "mentions_json, task_id, created_at FROM meeting_messages WHERE id = :messageId")
    suspend fun messageHeader(messageId: String): MeetingMessageEntity?

    @Query("UPDATE meeting_messages SET content = content || :suffix WHERE id = :messageId AND room_id = :roomId")
    suspend fun appendStreamSuffix(roomId: String, messageId: String, suffix: String): Int

    // The existing notebook save action supplies the room and up to 250,000 UTF-16 units of host text.
    // More than one match cannot identify the originating message.
    @Query("""SELECT id FROM meeting_messages WHERE room_id = :roomId AND author_type = 'host'
        AND (content = :text OR (:truncated AND instr(content, :text) = 1)) LIMIT 2""")
    suspend fun notebookHostMatches(roomId: String, text: String, truncated: Boolean): List<String>

    @Query("SELECT * FROM meeting_messages WHERE room_id = :roomId AND sort_index > :userSortIndex " +
        "AND sort_index < COALESCE((SELECT MIN(sort_index) FROM meeting_messages " +
        "WHERE room_id = :roomId AND sort_index > :userSortIndex AND author_type = 'user'), 2147483647) " +
        "AND author_type IN ('host', 'agent') AND TRIM(content) <> '' " +
        "ORDER BY sort_index DESC LIMIT 1")
    suspend fun lastTitleReply(roomId: String, userSortIndex: Int): MeetingMessageEntity?

    @Query("SELECT * FROM meeting_events WHERE room_id = :roomId AND type = :type ORDER BY id DESC LIMIT 1")
    suspend fun latestEvent(roomId: String, type: String): MeetingEventEntity?

    @Query("SELECT * FROM meeting_events WHERE room_id = :roomId AND type GLOB 'notebook_origin:*' ORDER BY id")
    suspend fun messageOriginEvents(roomId: String): List<MeetingEventEntity>

    @Query("SELECT * FROM meeting_events WHERE room_id = :roomId AND type LIKE 'workflow_checkpoint:%' ORDER BY id")
    suspend fun workflowCheckpoints(roomId: String): List<MeetingEventEntity>

    @Query("SELECT * FROM meeting_events WHERE type GLOB 'pending_turn:*' ORDER BY id")
    suspend fun pendingTurnEvents(): List<MeetingEventEntity>

    @Query("DELETE FROM meeting_events WHERE room_id = :roomId AND type = :type")
    suspend fun deleteEventType(roomId: String, type: String)

    @Query("SELECT * FROM meeting_events WHERE room_id = :roomId AND type LIKE 'accessibility_wait:%' ORDER BY id ASC")
    suspend fun accessibilityWaitEvents(roomId: String): List<MeetingEventEntity>

    // Only the most recent phase for each visible card; do not load the whole event journal into the UI.
    @Query("SELECT * FROM meeting_events WHERE room_id = :roomId " +
        "AND (type LIKE 'accessibility_wait:%' OR type LIKE 'approval_wait:%' OR type LIKE 'tool_activity:%' OR type LIKE 'stream_activity:%' OR type LIKE 'message_attachments:%' OR type LIKE 'workflow_checkpoint:%' OR type IN ('workflow_template_changed', 'workflow_round_reset')) " +
        "AND id IN (SELECT MAX(id) FROM meeting_events WHERE room_id = :roomId " +
        "AND (type LIKE 'accessibility_wait:%' OR type LIKE 'approval_wait:%' OR type LIKE 'tool_activity:%' OR type LIKE 'stream_activity:%' OR type LIKE 'message_attachments:%' OR type LIKE 'workflow_checkpoint:%' OR type IN ('workflow_template_changed', 'workflow_round_reset')) GROUP BY type) ORDER BY id")
    fun timelineEventsFlow(roomId: String): Flow<List<MeetingEventEntity>>

    @Query("SELECT * FROM meeting_events WHERE room_id = :roomId " +
        "AND (type LIKE 'accessibility_wait:%' OR type LIKE 'approval_wait:%' OR type LIKE 'tool_activity:%' OR type LIKE 'stream_activity:%' OR type LIKE 'message_attachments:%' OR type LIKE 'workflow_checkpoint:%' OR type IN ('workflow_template_changed', 'workflow_round_reset')) " +
        "AND id IN (SELECT MAX(id) FROM meeting_events WHERE room_id = :roomId " +
        "AND (type LIKE 'accessibility_wait:%' OR type LIKE 'approval_wait:%' OR type LIKE 'tool_activity:%' OR type LIKE 'stream_activity:%' OR type LIKE 'message_attachments:%' OR type LIKE 'workflow_checkpoint:%' OR type IN ('workflow_template_changed', 'workflow_round_reset')) GROUP BY type) ORDER BY id")
    suspend fun timelineEvents(roomId: String): List<MeetingEventEntity>

    @Query("SELECT * FROM meeting_events WHERE room_id = :roomId AND type LIKE 'tool_activity:%' ORDER BY id")
    suspend fun toolActivityEvents(roomId: String): List<MeetingEventEntity>

    @Query("SELECT * FROM meeting_events WHERE room_id = :roomId AND type LIKE 'stream_activity:%' ORDER BY id")
    suspend fun streamActivityEvents(roomId: String): List<MeetingEventEntity>

    @Query("SELECT * FROM meeting_events WHERE room_id = :roomId AND type LIKE 'message_attachments:%' ORDER BY id")
    suspend fun messageAttachmentEvents(roomId: String): List<MeetingEventEntity>

    @Query("SELECT * FROM meeting_events WHERE room_id = :roomId AND type IN (:eventTypes) ORDER BY id")
    suspend fun historyAttachmentEvents(roomId: String, eventTypes: List<String>): List<MeetingEventEntity>

    @Query("SELECT * FROM meeting_tasks WHERE room_id = :roomId ORDER BY created_at ASC")
    fun tasksFlow(roomId: String): Flow<List<MeetingTaskEntity>>

    @Query("SELECT * FROM meeting_tasks WHERE room_id = :roomId ORDER BY created_at ASC")
    suspend fun tasks(roomId: String): List<MeetingTaskEntity>

    @Query("SELECT author_profile FROM meeting_messages WHERE room_id = :roomId AND author_profile IS NOT NULL " +
        "UNION SELECT participant_profile FROM meeting_tasks WHERE room_id = :roomId")
    suspend fun profilesWithHistory(roomId: String): List<String>

    @Query("SELECT * FROM meeting_tasks WHERE id = :id AND room_id = :roomId")
    suspend fun taskInRoom(roomId: String, id: String): MeetingTaskEntity?

    @Query("SELECT COALESCE(MAX(sort_index), -1) FROM meeting_messages WHERE room_id = :roomId")
    suspend fun maxMessageSortIndex(roomId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRoomRow(room: MeetingRoomEntity): Long

    suspend fun insertRoom(room: MeetingRoomEntity) {
        check(insertRoomRow(room) != -1L) { "Meeting write failed (insertRoom)" }
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertParticipantRows(participants: List<MeetingParticipantEntity>): List<Long>

    suspend fun insertParticipants(participants: List<MeetingParticipantEntity>) {
        val ids = insertParticipantRows(participants)
        check(ids.size == participants.size && ids.none { it == -1L }) { "Meeting participant write failed" }
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessageRow(message: MeetingMessageEntity): Long

    suspend fun insertMessage(message: MeetingMessageEntity) {
        check(insertMessageRow(message) != -1L) { "Meeting write failed (insertMessage)" }
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTaskRow(task: MeetingTaskEntity): Long

    suspend fun insertTask(task: MeetingTaskEntity) {
        check(insertTaskRow(task) != -1L) { "Meeting write failed (insertTask)" }
    }

    @Insert
    suspend fun insertEventRow(event: MeetingEventEntity): Long

    suspend fun insertEvent(event: MeetingEventEntity) {
        check(insertEventRow(event) != -1L) { "Meeting write failed (insertEvent)" }
    }

    @Update
    suspend fun updateEventRow(event: MeetingEventEntity): Int

    suspend fun updateEvent(event: MeetingEventEntity) {
        check(updateEventRow(event) == 1) { "Meeting write failed (updateEvent)" }
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertParticipantContextRow(context: MeetingParticipantContextEntity): Long

    suspend fun upsertParticipantContext(context: MeetingParticipantContextEntity) {
        check(upsertParticipantContextRow(context) != -1L) { "Meeting write failed (upsertParticipantContext)" }
    }

    @Query(
        "SELECT * FROM meeting_participant_contexts WHERE room_id = :roomId AND profile_name = :profileName",
    )
    suspend fun participantContext(roomId: String, profileName: String): MeetingParticipantContextEntity?

    @Update
    suspend fun updateRoomRow(room: MeetingRoomEntity): Int

    suspend fun updateRoom(room: MeetingRoomEntity) {
        check(updateRoomRow(room) == 1) { "Meeting write failed (updateRoom)" }
    }

    @Query("UPDATE meeting_rooms SET status = :status, updated_at = :now WHERE id = :roomId")
    suspend fun updateRoomStatus(roomId: String, status: String, now: Long): Int

    @Update
    suspend fun updateTask(task: MeetingTaskEntity): Int

    @Query("DELETE FROM meeting_rooms WHERE id = :roomId")
    suspend fun deleteRoom(roomId: String)

    @Query("DELETE FROM meeting_participants WHERE room_id = :roomId")
    suspend fun deleteParticipants(roomId: String)

    @Query("DELETE FROM meeting_participants WHERE room_id = :roomId AND profile_name = :profileName")
    suspend fun deleteParticipant(roomId: String, profileName: String)

    @Query("DELETE FROM meeting_messages WHERE room_id = :roomId")
    suspend fun deleteMessages(roomId: String)

    @Query("DELETE FROM meeting_tasks WHERE room_id = :roomId")
    suspend fun deleteTasks(roomId: String)

    @Query("DELETE FROM meeting_events WHERE room_id = :roomId")
    suspend fun deleteEvents(roomId: String)

    @Query("DELETE FROM meeting_participant_contexts WHERE room_id = :roomId")
    suspend fun deleteParticipantContexts(roomId: String)
}
