package io.github.mangi.nexo.fork.jobs

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import io.github.zhh_lgtm.nexo.kernel.api.JobDomain
import io.github.zhh_lgtm.nexo.kernel.api.JobEvent
import io.github.zhh_lgtm.nexo.kernel.api.JobLease
import io.github.zhh_lgtm.nexo.kernel.api.JobRecord
import io.github.zhh_lgtm.nexo.kernel.api.JobState
import io.github.zhh_lgtm.nexo.kernel.api.JobWakeupTier

@Entity(
    tableName = "job_records",
    indices = [
        Index("parent_job_id"),
        Index(value = ["domain", "subject_id", "state"]),
        Index(value = ["idempotency_key"], unique = true),
    ],
)
data class JobRecordEntity(
    @PrimaryKey val id: String,
    val domain: String,
    @ColumnInfo(name = "subject_id") val subjectId: String,
    @ColumnInfo(name = "parent_job_id") val parentJobId: String? = null,
    @ColumnInfo(name = "idempotency_key") val idempotencyKey: String? = null,
    val state: String,
    @ColumnInfo(name = "owner_id") val ownerId: String? = null,
    val attempt: Int = 1,
    @ColumnInfo(name = "wakeup_tier") val wakeupTier: String? = null,
    @ColumnInfo(name = "error_code") val errorCode: String? = null,
    @ColumnInfo(name = "error_message") val errorMessage: String? = null,
    @ColumnInfo(name = "metadata_json") val metadataJson: String = "{}",
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "started_at") val startedAt: Long? = null,
    @ColumnInfo(name = "finished_at") val finishedAt: Long? = null,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

@Entity(
    tableName = "job_leases",
    foreignKeys = [
        ForeignKey(
            entity = JobRecordEntity::class,
            parentColumns = ["id"],
            childColumns = ["job_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("expires_at")],
)
data class JobLeaseEntity(
    @PrimaryKey @ColumnInfo(name = "job_id") val jobId: String,
    @ColumnInfo(name = "owner_id") val ownerId: String,
    @ColumnInfo(name = "acquired_at") val acquiredAt: Long,
    @ColumnInfo(name = "heartbeat_at") val heartbeatAt: Long,
    @ColumnInfo(name = "expires_at") val expiresAt: Long,
)

@Entity(
    tableName = "job_events",
    foreignKeys = [
        ForeignKey(
            entity = JobRecordEntity::class,
            parentColumns = ["id"],
            childColumns = ["job_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["job_id", "created_at"])],
)
data class JobEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "job_id") val jobId: String,
    @ColumnInfo(name = "event_type") val eventType: String,
    @ColumnInfo(name = "payload_json") val payloadJson: String = "{}",
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

fun JobRecordEntity.toContract(): JobRecord = JobRecord(
    id = id,
    domain = JobDomain.fromWireValue(domain) ?: JobDomain.SCHEDULED_TASK,
    subjectId = subjectId,
    parentJobId = parentJobId,
    idempotencyKey = idempotencyKey,
    state = JobState.fromWireValue(state) ?: JobState.FAILED,
    ownerId = ownerId,
    attempt = attempt.coerceAtLeast(1),
    wakeupTier = JobWakeupTier.fromWireValue(wakeupTier),
    errorCode = errorCode,
    errorMessage = errorMessage,
    metadataJson = metadataJson,
    createdAtMs = createdAt.coerceAtLeast(0L),
    startedAtMs = startedAt,
    finishedAtMs = finishedAt,
    updatedAtMs = updatedAt.coerceAtLeast(0L),
)

fun JobRecord.toEntity(): JobRecordEntity = JobRecordEntity(
    id = id,
    domain = domain.wireValue,
    subjectId = subjectId,
    parentJobId = parentJobId,
    idempotencyKey = idempotencyKey?.takeIf(String::isNotBlank),
    state = state.wireValue,
    ownerId = ownerId,
    attempt = attempt,
    wakeupTier = wakeupTier?.wireValue,
    errorCode = errorCode,
    errorMessage = errorMessage,
    metadataJson = metadataJson,
    createdAt = createdAtMs,
    startedAt = startedAtMs,
    finishedAt = finishedAtMs,
    updatedAt = updatedAtMs,
)

fun JobLeaseEntity.toContract(): JobLease = JobLease(
    jobId = jobId,
    ownerId = ownerId,
    acquiredAtMs = acquiredAt.coerceAtLeast(0L),
    heartbeatAtMs = heartbeatAt.coerceAtLeast(0L),
    expiresAtMs = expiresAt.coerceAtLeast(acquiredAt.coerceAtLeast(0L)),
)

fun JobEventEntity.toContract(): JobEvent = JobEvent(
    id = id,
    jobId = jobId,
    eventType = eventType,
    payloadJson = payloadJson,
    createdAtMs = createdAt.coerceAtLeast(0L),
)
