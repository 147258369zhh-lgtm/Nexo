package io.github.mangi.nexo.fork.tasks

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "agent_task_definitions")
internal data class AgentTaskDefinitionEntity(
    @PrimaryKey val id: String,
    val title: String,
    @ColumnInfo(name = "run_kind") val runKind: AgentTaskRunKind,
    @ColumnInfo(name = "target_id") val targetId: String,
    @ColumnInfo(name = "prompt_template") val promptTemplate: String,
    @ColumnInfo(name = "participant_config_json", defaultValue = "'{}'")
    val participantConfigJson: String = "{}",
    @ColumnInfo(name = "policy_json", defaultValue = "'{}'")
    val policyJson: String = "{}",
    val enabled: Boolean = true,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    /** 任务小记事本：模型在无人值守运行中用 scheduled_task_update_memo 读写，不参与排期与定义指纹。 */
    @ColumnInfo(name = "memo", defaultValue = "''") val memo: String = "",
)

@Entity(
    tableName = "agent_task_schedules",
    foreignKeys = [
        ForeignKey(
            entity = AgentTaskDefinitionEntity::class,
            parentColumns = ["id"],
            childColumns = ["definition_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("definition_id"),
        Index(value = ["paused", "next_run_at"]),
    ],
)
internal data class AgentTaskScheduleEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "definition_id") val definitionId: String,
    val kind: AgentScheduleKind,
    @ColumnInfo(name = "start_at") val startAt: Long,
    @ColumnInfo(name = "end_at") val endAt: Long?,
    @ColumnInfo(name = "interval_minutes") val intervalMinutes: Long?,
    @ColumnInfo(name = "local_hour") val localHour: Int?,
    @ColumnInfo(name = "local_minute") val localMinute: Int?,
    @ColumnInfo(name = "weekdays_mask") val weekdaysMask: Int?,
    @ColumnInfo(name = "time_zone_id") val timeZoneId: String,
    @ColumnInfo(name = "missed_run_policy") val missedRunPolicy: MissedRunPolicy,
    @ColumnInfo(name = "last_scheduled_for") val lastScheduledFor: Long?,
    @ColumnInfo(name = "next_run_at") val nextRunAt: Long?,
    val paused: Boolean,
    @ColumnInfo(name = "revision") val revision: Long,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "month_day") val monthDay: Int? = null,
    @ColumnInfo(name = "calendar_json", defaultValue = "'{}'") val calendarJson: String = "{}",
)

internal fun AgentTaskScheduleEntity.toRule(): AgentScheduleRule = AgentScheduleRule(
    kind = kind,
    startAt = startAt,
    endAt = endAt,
    intervalMinutes = intervalMinutes,
    localHour = localHour,
    localMinute = localMinute,
    weekdaysMask = weekdaysMask,
    timeZoneId = timeZoneId,
    monthDay = monthDay,
    calendar = AgentScheduleCalendar.fromJson(calendarJson),
)

@Entity(
    tableName = "agent_task_runs",
    foreignKeys = [
        ForeignKey(
            entity = AgentTaskDefinitionEntity::class,
            parentColumns = ["id"],
            childColumns = ["definition_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = AgentTaskScheduleEntity::class,
            parentColumns = ["id"],
            childColumns = ["schedule_id"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [
        Index("definition_id"),
        Index("schedule_id"),
        Index(value = ["state", "scheduled_for"]),
        Index(value = ["idempotency_key"], unique = true),
        Index(value = ["local_run_id"], unique = true),
        Index(value = ["a2a_agent_id", "a2a_task_id"]),
    ],
)
internal data class AgentTaskRunEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "definition_id") val definitionId: String,
    @ColumnInfo(name = "schedule_id") val scheduleId: String?,
    @ColumnInfo(name = "scheduled_for") val scheduledFor: Long,
    val attempt: Int,
    @ColumnInfo(name = "idempotency_key") val idempotencyKey: String,
    val state: AgentTaskState,
    @ColumnInfo(name = "local_run_id") val localRunId: String? = null,
    @ColumnInfo(name = "result_ref") val resultRef: String? = null,
    @ColumnInfo(name = "error_code") val errorCode: String? = null,
    @ColumnInfo(name = "error_message") val errorMessage: String? = null,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "started_at") val startedAt: Long? = null,
    @ColumnInfo(name = "finished_at") val finishedAt: Long? = null,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    /** Remote A2A peer bound to this logical run; survives restarts and re-dispatch. */
    @ColumnInfo(name = "a2a_agent_id") val a2aAgentId: String? = null,
    /** Remote A2A task id used when this run is resumed instead of re-sending its prompt. */
    @ColumnInfo(name = "a2a_task_id") val a2aTaskId: String? = null,
    @ColumnInfo(name = "a2a_context_id") val a2aContextId: String? = null,
    /** Stable id of the A2A message sent for this run; never the per-dispatch runtime id. */
    @ColumnInfo(name = "a2a_message_id") val a2aMessageId: String? = null,
    /** Sequence of the last recorded A2A message so continuations keep one stable message id. */
    @ColumnInfo(name = "a2a_message_seq", defaultValue = "0") val a2aMessageSeq: Int = 0,
    @ColumnInfo(name = "a2a_deadline_at") val a2aDeadlineAt: Long? = null,
    @ColumnInfo(name = "a2a_review_decision") val a2aReviewDecision: String? = null,
    /** Bounded step cursor, variables and absolute WAIT deadline; never transcript/tool arguments. */
    @ColumnInfo(name = "workflow_checkpoint_json", defaultValue = "'{}'")
    val workflowCheckpointJson: String = "{}",
    /** 结果交付状态：NONE 未结算 / DELIVERED 已通知 / NO_CHANGE 无变化 / SILENT 静默 / NOT_REQUIRED 无需通知 / NOTIFIED_OFF 通知关闭 / RETRIED 等待重试。 */
    @ColumnInfo(name = "delivery_state", defaultValue = "'NONE'") val deliveryState: String = "NONE",
    /** 本运行是否已经发出过结果通知或失败告警，用于防止恢复路径重复提醒。 */
    @ColumnInfo(name = "notified", defaultValue = "0") val notified: Boolean = false,
)

@Entity(
    tableName = "agent_task_leases",
    foreignKeys = [
        ForeignKey(
            entity = AgentTaskRunEntity::class,
            parentColumns = ["id"],
            childColumns = ["run_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("expires_at")],
)
internal data class AgentTaskLeaseEntity(
    @PrimaryKey @ColumnInfo(name = "run_id") val runId: String,
    val owner: String,
    @ColumnInfo(name = "expires_at") val expiresAt: Long,
    @ColumnInfo(name = "heartbeat_at") val heartbeatAt: Long,
)

@Entity(
    tableName = "agent_task_events",
    foreignKeys = [
        ForeignKey(
            entity = AgentTaskRunEntity::class,
            parentColumns = ["id"],
            childColumns = ["run_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["run_id", "created_at"])],
)
internal data class AgentTaskEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "run_id") val runId: String,
    @ColumnInfo(name = "event_type") val eventType: String,
    @ColumnInfo(name = "payload_json") val payloadJson: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

@Entity(
    tableName = "agent_task_attention",
    foreignKeys = [
        ForeignKey(
            entity = AgentTaskRunEntity::class,
            parentColumns = ["id"],
            childColumns = ["run_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("run_id"),
        Index(value = ["status", "created_at"]),
    ],
)
internal data class AgentTaskAttentionEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "run_id") val runId: String,
    val kind: AgentTaskAttentionKind,
    val status: AgentTaskAttentionStatus,
    val title: String,
    val body: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "resolved_at") val resolvedAt: Long? = null,
)

internal data class AgentTaskStaleExecutionRow(
    @ColumnInfo(name = "run_id") val runId: String,
    @ColumnInfo(name = "definition_id") val definitionId: String,
    @ColumnInfo(name = "run_kind") val runKind: AgentTaskRunKind,
    @ColumnInfo(name = "lease_missing") val leaseMissing: Boolean,
    @ColumnInfo(name = "receipt_recheck") val receiptRecheck: Boolean = false,
    val state: AgentTaskState,
    @ColumnInfo(name = "local_run_id") val localRunId: String? = null,
    @ColumnInfo(name = "a2a_task_id") val a2aTaskId: String? = null,
    @ColumnInfo(name = "a2a_message_id") val a2aMessageId: String? = null,
    @ColumnInfo(name = "workflow_checkpoint_json") val workflowCheckpointJson: String = "{}",
)
