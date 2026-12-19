package io.github.mangi.nexo.fork.tasks

import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

private const val A2A_REVIEW_TIMEOUT_MILLIS = 24L * 60L * 60L * 1000L

internal fun a2aReviewDeadline(now: Long): Long =
    if (now > Long.MAX_VALUE - A2A_REVIEW_TIMEOUT_MILLIS) Long.MAX_VALUE else now + A2A_REVIEW_TIMEOUT_MILLIS

/** Dispatch intents and receipts share one event log and the same Room transaction. */
interface AgentTaskDispatchDao : AgentTaskCatalogDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertEvent(event: AgentTaskEventEntity)

    suspend fun appendEvent(runId: String, type: String, payloadJson: String, now: Long) {
        insertEvent(
            AgentTaskEventEntity(
                runId = runId,
                eventType = type,
                payloadJson = payloadJson,
                createdAt = now,
            ),
        )
    }

    @Query(
        "SELECT * FROM agent_task_runs WHERE a2a_agent_id = :agentId AND a2a_task_id = :remoteTaskId " +
            "ORDER BY created_at DESC, id LIMIT 1",
    )
    suspend fun runByRemoteTask(agentId: String, remoteTaskId: String): AgentTaskRunEntity?

    @Query(
        """
        UPDATE agent_task_runs
        SET a2a_agent_id = :agentId, a2a_message_id = :messageId, a2a_message_seq = :messageSeq,
            a2a_deadline_at = COALESCE(a2a_deadline_at, :deadline), updated_at = :now
        WHERE id = :runId AND state = 'RUNNING'
          AND a2a_task_id IS NULL AND a2a_message_id IS NULL
        """,
    )
    suspend fun recordA2ADispatchIntentRow(
        runId: String,
        agentId: String,
        messageId: String,
        messageSeq: Int,
        now: Long,
        deadline: Long,
    ): Int

    /**
     * Records the dispatch intent before the request leaves the device. A later restart can tell
     * that a message id exists without a remote task, so it reports an unknown outcome instead of
     * replaying the prompt and risking a duplicate external effect.
     */
    @Transaction
    suspend fun recordA2ADispatchIntent(
        runId: String,
        agentId: String,
        messageId: String,
        messageSeq: Int,
        now: Long,
    ): Boolean {
        if (recordA2ADispatchIntentRow(runId, agentId, messageId, messageSeq, now, a2aReviewDeadline(now)) == 0) return false
        appendEvent(
            runId,
            "A2A_DISPATCH_INTENT",
            "{\"agentId\":${org.json.JSONObject.quote(agentId)},\"messageId\":${org.json.JSONObject.quote(messageId)}}",
            now,
        )
        return true
    }

    @Query(
        """
        UPDATE agent_task_runs
        SET a2a_agent_id = :agentId, a2a_message_id = :messageId, a2a_message_seq = :messageSeq,
            updated_at = :now
        WHERE id = :runId AND state = 'RUNNING'
          AND a2a_agent_id = :agentId AND a2a_task_id = :remoteTaskId AND a2a_message_seq = :expectedSeq
        """,
    )
    suspend fun recordA2AContinuationIntentRow(
        runId: String,
        agentId: String,
        remoteTaskId: String,
        messageId: String,
        expectedSeq: Int,
        messageSeq: Int,
        now: Long,
    ): Int

    /**
     * Continuations are submitted to the original remote task with one stable message id per
     * attempt, so a peer can deduplicate a resume that is retried after a restart.
     */
    @Transaction
    suspend fun recordA2AContinuationIntent(
        runId: String,
        agentId: String,
        remoteTaskId: String,
        messageId: String,
        expectedSeq: Int,
        messageSeq: Int,
        now: Long,
    ): Boolean {
        if (recordA2AContinuationIntentRow(
                runId = runId,
                agentId = agentId,
                remoteTaskId = remoteTaskId,
                messageId = messageId,
                expectedSeq = expectedSeq,
                messageSeq = messageSeq,
                now = now,
            ) == 0
        ) {
            return false
        }
        appendEvent(
            runId,
            "A2A_CONTINUATION_INTENT",
            "{\"messageId\":${org.json.JSONObject.quote(messageId)},\"seq\":$messageSeq}",
            now,
        )
        return true
    }

    @Query(
        """
        UPDATE agent_task_runs SET a2a_task_id = :remoteTaskId,
            a2a_context_id = COALESCE(:contextId, a2a_context_id), updated_at = :now
        WHERE id = :runId AND state = 'RUNNING' AND a2a_agent_id = :agentId
          AND a2a_message_id IS NOT NULL AND (a2a_task_id IS NULL OR a2a_task_id = :remoteTaskId)
          AND (a2a_context_id IS NULL OR :contextId IS NULL OR a2a_context_id = :contextId)
        """,
    )
    suspend fun bindA2ARemoteTaskRow(runId: String, agentId: String, remoteTaskId: String, contextId: String?, now: Long): Int

    @Transaction
    suspend fun bindA2ARemoteTask(runId: String, agentId: String, remoteTaskId: String, contextId: String?, now: Long): Boolean {
        if (remoteTaskId.isBlank()) return false
        val previous = run(runId) ?: return false
        if (bindA2ARemoteTaskRow(runId, agentId, remoteTaskId, contextId, now) == 0) return false
        if (previous.a2aTaskId == remoteTaskId) return true
        appendEvent(runId, "A2A_REMOTE_BOUND", "{\"agentId\":${org.json.JSONObject.quote(agentId)},\"remoteTaskId\":${org.json.JSONObject.quote(remoteTaskId)}}", now)
        return true
    }
}
