package io.github.mangi.nexo.fork.jobs

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import io.github.zhh_lgtm.nexo.kernel.api.JobCancelReport
import io.github.zhh_lgtm.nexo.kernel.api.JobDomain
import io.github.zhh_lgtm.nexo.kernel.api.JobLease
import io.github.zhh_lgtm.nexo.kernel.api.JobRecoveryReport
import io.github.zhh_lgtm.nexo.kernel.api.JobState

@Dao
interface JobKernelDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRecordIgnore(record: JobRecordEntity): Long

    @Query("SELECT * FROM job_records WHERE id = :jobId LIMIT 1")
    suspend fun record(jobId: String): JobRecordEntity?

    @Query("SELECT * FROM job_records WHERE parent_job_id = :parentJobId ORDER BY created_at ASC, id ASC")
    suspend fun childrenOf(parentJobId: String): List<JobRecordEntity>

    @Query(
        "SELECT * FROM job_records WHERE domain = :domain AND subject_id = :subjectId " +
            "ORDER BY created_at DESC, id DESC",
    )
    suspend fun recordsForSubject(domain: String, subjectId: String): List<JobRecordEntity>

    @Query(
        "SELECT * FROM job_records WHERE domain = :domain AND subject_id = :subjectId " +
            "AND state IN ('queued', 'leased', 'running', 'waiting') " +
            "ORDER BY created_at DESC, id DESC",
    )
    suspend fun activeRecordsForSubject(domain: String, subjectId: String): List<JobRecordEntity>

    @Query("SELECT * FROM job_leases WHERE job_id = :jobId LIMIT 1")
    suspend fun lease(jobId: String): JobLeaseEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLease(lease: JobLeaseEntity)

    @Query(
        "UPDATE job_leases SET heartbeat_at = :nowMs, expires_at = :expiresAtMs " +
            "WHERE job_id = :jobId AND owner_id = :ownerId AND expires_at > :nowMs",
    )
    suspend fun renewLeaseRow(
        jobId: String,
        ownerId: String,
        nowMs: Long,
        expiresAtMs: Long,
    ): Int

    @Query("DELETE FROM job_leases WHERE job_id = :jobId AND owner_id = :ownerId")
    suspend fun deleteLeaseForOwner(jobId: String, ownerId: String): Int

    @Query("DELETE FROM job_leases WHERE job_id = :jobId")
    suspend fun deleteLease(jobId: String): Int

    @Insert
    suspend fun insertEvent(event: JobEventEntity): Long

    @Query("SELECT * FROM job_events WHERE job_id = :jobId ORDER BY created_at ASC, id ASC")
    suspend fun eventsFor(jobId: String): List<JobEventEntity>

    @Query("UPDATE job_records SET updated_at = :nowMs WHERE id = :jobId")
    suspend fun touchRecord(jobId: String, nowMs: Long): Int

    @Query(
        "UPDATE job_records SET state = :nextState, owner_id = :ownerId, updated_at = :nowMs " +
            "WHERE id = :jobId AND state = :expectedState",
    )
    suspend fun updateStateAndOwner(
        jobId: String,
        expectedState: String,
        nextState: String,
        ownerId: String,
        nowMs: Long,
    ): Int

    @Query(
        "UPDATE job_records " +
            "SET state = :nextState, " +
            "    owner_id = COALESCE(:nextOwnerId, owner_id), " +
            "    started_at = CASE WHEN :setStartedAt = 1 AND started_at IS NULL THEN :nowMs ELSE started_at END, " +
            "    finished_at = CASE WHEN :setFinishedAt = 1 THEN :nowMs ELSE finished_at END, " +
            "    error_code = CASE WHEN :clearError = 1 THEN NULL WHEN :errorCode IS NOT NULL THEN :errorCode ELSE error_code END, " +
            "    error_message = CASE WHEN :clearError = 1 THEN NULL WHEN :errorMessage IS NOT NULL THEN :errorMessage ELSE error_message END, " +
            "    updated_at = :nowMs " +
            "WHERE id = :jobId AND state = :expectedState " +
            "  AND (:requiredOwner IS NULL OR owner_id = :requiredOwner OR (:allowUnowned = 1 AND owner_id IS NULL))",
    )
    suspend fun compareAndSetStateRow(
        jobId: String,
        expectedState: String,
        nextState: String,
        requiredOwner: String?,
        allowUnowned: Int,
        nextOwnerId: String?,
        setStartedAt: Int,
        setFinishedAt: Int,
        clearError: Int,
        errorCode: String?,
        errorMessage: String?,
        nowMs: Long,
    ): Int

    @Query(
        "UPDATE job_records " +
            "SET state = 'canceled', error_code = 'CANCELED', error_message = :reason, " +
            "    finished_at = :nowMs, updated_at = :nowMs " +
            "WHERE id = :jobId AND state IN ('queued', 'leased', 'running', 'waiting')",
    )
    suspend fun markCanceledIfActive(jobId: String, reason: String, nowMs: Long): Int

    @Query(
        "UPDATE job_records " +
            "SET state = 'interrupted', error_code = 'STALE_LEASE_INTERRUPTED', " +
            "    error_message = :reason, finished_at = :nowMs, updated_at = :nowMs " +
            "WHERE id = :jobId AND state IN ('leased', 'running')",
    )
    suspend fun markInterruptedIfActive(jobId: String, reason: String, nowMs: Long): Int

    @Query(
        "SELECT r.* FROM job_records AS r " +
            "LEFT JOIN job_leases AS l ON l.job_id = r.id " +
            "WHERE r.state IN ('leased', 'running') " +
            "  AND (:domain IS NULL OR r.domain = :domain) " +
            "  AND (l.job_id IS NULL OR l.expires_at <= :nowMs " +
            "       OR (:activeOwnerId IS NOT NULL AND l.owner_id != :activeOwnerId)) " +
            "ORDER BY r.updated_at ASC, r.id ASC",
    )
    suspend fun staleActiveJobs(nowMs: Long, domain: String?, activeOwnerId: String? = null): List<JobRecordEntity>

    @Transaction
    suspend fun enqueueAtomic(record: JobRecordEntity): Boolean {
        val inserted = insertRecordIgnore(record)
        if (inserted == -1L) return false
        insertEvent(
            JobEventEntity(
                jobId = record.id,
                eventType = "job_enqueued",
                payloadJson = """{"state":"${record.state}","domain":"${record.domain}"}""",
                createdAt = record.createdAt,
            ),
        )
        return true
    }

    @Transaction
    suspend fun acquireLeaseAtomic(
        jobId: String,
        ownerId: String,
        nowMs: Long,
        leaseDurationMs: Long,
    ): JobLease? {
        require(ownerId.isNotBlank()) { "ownerId must not be blank" }
        require(leaseDurationMs > 0L) { "leaseDurationMs must be > 0" }
        val row = record(jobId) ?: return null
        val state = JobState.fromWireValue(row.state) ?: return null
        // A process owner is shared by concurrent callers. A heartbeat is the only renewal path.
        // Interrupted executions go through stale recovery, never through a second dispatch.
        if (state != JobState.QUEUED && state != JobState.WAITING) return null
        if (lease(jobId)?.let { it.expiresAt > nowMs } == true) return null
        val nextState = JobState.LEASED
        val updated = updateStateAndOwner(
            jobId = jobId,
            expectedState = row.state,
            nextState = nextState.wireValue,
            ownerId = ownerId,
            nowMs = nowMs,
        )
        if (updated == 0) return null
        val expiresAt = saturatingAdd(nowMs, leaseDurationMs)
        val leaseEntity = JobLeaseEntity(
            jobId = jobId,
            ownerId = ownerId,
            acquiredAt = nowMs,
            heartbeatAt = nowMs,
            expiresAt = expiresAt,
        )
        upsertLease(leaseEntity)
        insertEvent(
            JobEventEntity(
                jobId = jobId,
                eventType = "lease_acquired",
                payloadJson = """{"ownerId":"$ownerId","expiresAtMs":$expiresAt}""",
                createdAt = nowMs,
            ),
        )
        return leaseEntity.toContract()
    }

    @Transaction
    suspend fun renewLeaseAtomic(
        jobId: String,
        ownerId: String,
        nowMs: Long,
        leaseDurationMs: Long,
    ): Boolean {
        require(leaseDurationMs > 0L) { "leaseDurationMs must be > 0" }
        val row = record(jobId) ?: return false
        val state = JobState.fromWireValue(row.state) ?: return false
        if (state.isTerminal) return false
        val updated = renewLeaseRow(
            jobId = jobId,
            ownerId = ownerId,
            nowMs = nowMs,
            expiresAtMs = saturatingAdd(nowMs, leaseDurationMs),
        )
        if (updated == 0) return false
        touchRecord(jobId, nowMs)
        return true
    }

    @Transaction
    suspend fun transitionStateAtomic(
        jobId: String,
        expectedState: JobState,
        nextState: JobState,
        ownerId: String?,
        nowMs: Long,
        errorCode: String?,
        errorMessage: String?,
    ): Boolean {
        if (!expectedState.canTransitionTo(nextState)) return false
        if (expectedState.isActiveExecution && ownerId == null) return false
        if (expectedState.isActiveExecution &&
            (nextState == JobState.RUNNING || nextState == JobState.SUCCEEDED || nextState == JobState.WAITING)
        ) {
            val held = lease(jobId) ?: return false
            if (held.ownerId != ownerId || held.expiresAt <= nowMs) return false
        }
        val allowUnowned = if (expectedState.isActiveExecution) 0 else 1
        val updated = compareAndSetStateRow(
            jobId = jobId,
            expectedState = expectedState.wireValue,
            nextState = nextState.wireValue,
            requiredOwner = ownerId,
            allowUnowned = allowUnowned,
            nextOwnerId = ownerId,
            setStartedAt = if (nextState == JobState.RUNNING) 1 else 0,
            setFinishedAt = if (nextState.isTerminal) 1 else 0,
            clearError = if (nextState == JobState.SUCCEEDED) 1 else 0,
            errorCode = errorCode,
            errorMessage = errorMessage,
            nowMs = nowMs,
        )
        if (updated == 0) return false
        if (nextState.isTerminal || nextState == JobState.WAITING) {
            deleteLease(jobId)
        }
        insertEvent(
            JobEventEntity(
                jobId = jobId,
                eventType = "state_${nextState.wireValue}",
                payloadJson = """{"from":"${expectedState.wireValue}","to":"${nextState.wireValue}"}""",
                createdAt = nowMs,
            ),
        )
        return true
    }

    @Transaction
    suspend fun cancelTreeAtomic(
        rootJobId: String,
        reason: String,
        nowMs: Long,
    ): JobCancelReport {
        val queue = ArrayDeque<String>()
        val visited = linkedSetOf<String>()
        val canceled = mutableListOf<String>()
        val terminal = mutableListOf<String>()
        if (record(rootJobId) != null) {
            queue.addLast(rootJobId)
            visited.add(rootJobId)
        }
        while (queue.isNotEmpty()) {
            val currentId = queue.removeFirst()
            val row = record(currentId) ?: continue
            val state = JobState.fromWireValue(row.state)
            if (state == null || state.isTerminal) {
                terminal += currentId
            } else {
                val updated = markCanceledIfActive(currentId, reason, nowMs)
                if (updated > 0) {
                    deleteLease(currentId)
                    insertEvent(
                        JobEventEntity(
                            jobId = currentId,
                            eventType = "job_canceled",
                            payloadJson = """{"rootJobId":"$rootJobId"}""",
                            createdAt = nowMs,
                        ),
                    )
                    canceled += currentId
                } else {
                    terminal += currentId
                }
            }
            childrenOf(currentId).forEach { child ->
                if (visited.add(child.id)) {
                    queue.addLast(child.id)
                }
            }
        }
        return JobCancelReport(
            rootJobId = rootJobId,
            canceledJobIds = canceled,
            alreadyTerminalIds = terminal,
            canceledAtMs = nowMs,
        )
    }

    @Transaction
    suspend fun recoverStaleLeasesAtomic(
        nowMs: Long,
        domain: JobDomain?,
        activeOwnerId: String? = null,
    ): JobRecoveryReport {
        val staleRows = staleActiveJobs(nowMs, domain?.wireValue, activeOwnerId)
        val recoveredIds = mutableListOf<String>()
        val byDomain = linkedMapOf<JobDomain, Int>()
        val reason = "进程中断或租约过期，未自动重放可能产生外部副作用的任务"
        staleRows.forEach { row ->
            val updated = markInterruptedIfActive(row.id, reason, nowMs)
            if (updated > 0) {
                deleteLease(row.id)
                insertEvent(
                    JobEventEntity(
                        jobId = row.id,
                        eventType = "job_interrupted_recovered",
                        payloadJson = """{"previousState":"${row.state}","retry":"user_required"}""",
                        createdAt = nowMs,
                    ),
                )
                recoveredIds += row.id
                val parsedDomain = JobDomain.fromWireValue(row.domain) ?: JobDomain.SCHEDULED_TASK
                byDomain[parsedDomain] = (byDomain[parsedDomain] ?: 0) + 1
            }
        }
        return JobRecoveryReport(
            recoveredJobIds = recoveredIds,
            recoveredByDomain = byDomain,
            checkedAtMs = nowMs,
        )
    }

    private fun saturatingAdd(left: Long, right: Long): Long =
        if (right > 0L && left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right
}
