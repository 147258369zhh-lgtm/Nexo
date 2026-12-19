package io.github.mangi.nexo.fork.tasks

import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update

/** Definition, schedule and run queries used by the task catalog and scheduler. */
interface AgentTaskCatalogDao {
    @Query("SELECT * FROM agent_task_definitions ORDER BY updated_at DESC, id")
    fun observeDefinitions(): kotlinx.coroutines.flow.Flow<List<AgentTaskDefinitionEntity>>

    @Query("SELECT * FROM agent_task_definitions ORDER BY updated_at DESC, id")
    suspend fun definitionsNow(): List<AgentTaskDefinitionEntity>

    @Query("SELECT * FROM agent_task_schedules ORDER BY created_at DESC, id")
    fun observeSchedules(): kotlinx.coroutines.flow.Flow<List<AgentTaskScheduleEntity>>

    @Query("SELECT * FROM agent_task_schedules ORDER BY created_at DESC, id")
    suspend fun schedulesNow(): List<AgentTaskScheduleEntity>

    @Query("SELECT * FROM agent_task_runs ORDER BY scheduled_for DESC, created_at DESC, id LIMIT 100")
    fun observeRecentRuns(): kotlinx.coroutines.flow.Flow<List<AgentTaskRunEntity>>

    @Query("""
        SELECT run.* FROM agent_task_runs AS run
        WHERE run.id = (
            SELECT candidate.id FROM agent_task_runs AS candidate
            WHERE candidate.definition_id = run.definition_id
            ORDER BY candidate.created_at DESC, candidate.id DESC LIMIT 1
        )
    """)
    fun observeLatestRuns(): kotlinx.coroutines.flow.Flow<List<AgentTaskRunEntity>>

    @Query("""
        SELECT DISTINCT run.* FROM agent_task_runs AS run
        INNER JOIN agent_task_attention AS attention ON attention.run_id = run.id
        WHERE attention.status = 'OPEN'
    """)
    fun observeAttentionRuns(): kotlinx.coroutines.flow.Flow<List<AgentTaskRunEntity>>

    @Query("SELECT * FROM agent_task_runs WHERE state = 'A2A_REVIEW' AND a2a_review_decision IS NULL ORDER BY updated_at, id")
    fun observeReviewRuns(): kotlinx.coroutines.flow.Flow<List<AgentTaskRunEntity>>

    @Query("""
        SELECT run.* FROM agent_task_runs AS run
        JOIN agent_task_definitions AS definition ON definition.id = run.definition_id
        WHERE run.state = 'A2A_REVIEW' AND run.error_code = 'A2A_DISPATCH_UNKNOWN'
          AND run.a2a_review_decision IS NULL AND run.a2a_deadline_at > :now
          AND run.a2a_message_seq = 0 AND run.a2a_message_id = 'a2a-run:' || run.id || ':0'
          AND definition.run_kind = 'A2A' AND definition.target_id = run.a2a_agent_id AND definition.enabled = 1
        ORDER BY run.updated_at, run.id
    """)
    suspend fun recoverableA2ADispatches(now: Long): List<AgentTaskRunEntity>

    @Query("SELECT * FROM agent_task_attention WHERE status = 'OPEN' ORDER BY created_at, id")
    fun observeOpenAttention(): kotlinx.coroutines.flow.Flow<List<AgentTaskAttentionEntity>>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertDefinition(definition: AgentTaskDefinitionEntity)

    @Update suspend fun updateDefinition(definition: AgentTaskDefinitionEntity)

    @Query("SELECT COUNT(*) FROM agent_task_runs WHERE definition_id = :id AND state IN ('QUEUED','LEASED','RUNNING','WAITING_INPUT','WAITING_AUTH','WAITING_REMOTE','A2A_REVIEW')")
    suspend fun activeCount(id: String): Int

    @Query("SELECT COUNT(*) FROM agent_task_runs WHERE definition_id = :id AND state IN ('QUEUED','LEASED','RUNNING','WAITING_REMOTE')")
    suspend fun runningOrQueuedCount(id: String): Int

    @Query("""
        SELECT COUNT(*) FROM agent_task_runs AS run WHERE run.state IN ('LEASED','RUNNING')
        AND NOT EXISTS (SELECT 1 FROM agent_task_leases AS lease
                        WHERE lease.run_id = run.id AND lease.owner = '$RECEIPT_RECHECK_OWNER')
    """)
    suspend fun executingCount(): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSchedule(schedule: AgentTaskScheduleEntity)
    @Update suspend fun updateSchedule(schedule: AgentTaskScheduleEntity)
    @Query("DELETE FROM agent_task_schedules WHERE definition_id = :id")
    suspend fun deleteSchedules(id: String)

    @Query("UPDATE agent_task_schedules SET paused = :paused, next_run_at = :nextRunAt, revision = revision + 1, updated_at = :now WHERE id = :scheduleId")
    suspend fun setSchedulePausedRow(
        scheduleId: String,
        paused: Boolean,
        nextRunAt: Long?,
        now: Long,
    ): Int

    @Query("DELETE FROM agent_task_definitions WHERE id = :definitionId")
    suspend fun deleteDefinition(definitionId: String)

    @Transaction
    suspend fun deleteDefinitionIfIdle(definitionId: String) {
        require(activeCount(definitionId) == 0) { "请先结束该任务的运行再删除" }
        deleteDefinition(definitionId)
    }

    @Query("SELECT * FROM agent_task_definitions WHERE id = :id")
    suspend fun definition(id: String): AgentTaskDefinitionEntity?

    @Query("SELECT * FROM agent_task_schedules WHERE id = :id")
    suspend fun schedule(id: String): AgentTaskScheduleEntity?

    @Query(
        """
        SELECT MIN(schedule.next_run_at)
        FROM agent_task_schedules AS schedule
        INNER JOIN agent_task_definitions AS definition
            ON definition.id = schedule.definition_id
        WHERE schedule.paused = 0
          AND definition.enabled = 1
          AND schedule.next_run_at IS NOT NULL
        """,
    )
    suspend fun earliestNextRunAt(): Long?

    @Query("SELECT * FROM agent_task_runs WHERE id = :id")
    suspend fun run(id: String): AgentTaskRunEntity?

    @Query("SELECT id FROM agent_task_runs WHERE state NOT IN (:terminalStates)")
    suspend fun pendingReceiptOwners(terminalStates: List<AgentTaskState>): List<String>

    @Query("SELECT * FROM agent_task_runs WHERE definition_id = :definitionId ORDER BY created_at, id")
    suspend fun runsForDefinition(definitionId: String): List<AgentTaskRunEntity>

    @Query("SELECT * FROM agent_task_runs WHERE id = :id")
    fun runFlow(id: String): kotlinx.coroutines.flow.Flow<AgentTaskRunEntity?>

    @Query("SELECT * FROM agent_task_events WHERE run_id = :runId ORDER BY created_at, id")
    suspend fun events(runId: String): List<AgentTaskEventEntity>
    @Query("SELECT * FROM agent_task_events WHERE run_id = :runId ORDER BY created_at, id")
    fun observeEvents(runId: String): kotlinx.coroutines.flow.Flow<List<AgentTaskEventEntity>>

    @Query("SELECT * FROM agent_task_attention WHERE status = 'OPEN' ORDER BY created_at, id")
    suspend fun openAttention(): List<AgentTaskAttentionEntity>

    @Query(
        """
        SELECT schedule.* FROM agent_task_schedules AS schedule
        INNER JOIN agent_task_definitions AS definition
            ON definition.id = schedule.definition_id
        WHERE schedule.paused = 0
          AND definition.enabled = 1
          AND schedule.next_run_at IS NOT NULL
          AND schedule.next_run_at <= :now
          AND NOT EXISTS (
              SELECT 1 FROM automation_triggers AS event_trigger
              WHERE event_trigger.definitionId = schedule.definition_id AND event_trigger.enabled = 1
          )
        ORDER BY schedule.next_run_at, schedule.id
        LIMIT :limit
        """,
    )
    suspend fun dueSchedules(now: Long, limit: Int): List<AgentTaskScheduleEntity>
}
