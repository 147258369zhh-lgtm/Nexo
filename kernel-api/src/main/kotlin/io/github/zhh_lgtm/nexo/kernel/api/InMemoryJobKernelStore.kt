package io.github.zhh_lgtm.nexo.kernel.api

/**
 * Thread-safe pure-Kotlin in-memory implementation of [JobKernelStore] for fast JVM tests.
 */
class InMemoryJobKernelStore : JobKernelStore {
    private val lock = Any()
    private val records = linkedMapOf<String, JobRecord>()
    private val leases = linkedMapOf<String, JobLease>()
    private val events = mutableListOf<JobEvent>()
    private var nextEventId = 1L

    override suspend fun enqueue(record: JobRecord): Boolean = synchronized(lock) {
        if (record.id in records) return false
        val key = record.idempotencyKey?.takeIf { it.isNotBlank() }
        if (key != null && records.values.any { it.idempotencyKey == key }) return false
        records[record.id] = record
        recordEventLocked(record.id, "job_enqueued", """{"state":"${record.state.wireValue}"}""", record.createdAtMs)
        true
    }

    override suspend fun get(jobId: String): JobRecord? = synchronized(lock) { records[jobId] }

    override suspend fun childrenOf(parentJobId: String): List<JobRecord> = synchronized(lock) {
        records.values.filter { it.parentJobId == parentJobId }
    }

    override suspend fun listByDomainAndSubject(
        domain: JobDomain,
        subjectId: String,
        activeOnly: Boolean,
    ): List<JobRecord> = synchronized(lock) {
        records.values.filter { row ->
            row.domain == domain && row.subjectId == subjectId && (!activeOnly || !row.state.isTerminal)
        }
    }

    override suspend fun acquireLease(
        jobId: String,
        ownerId: String,
        nowMs: Long,
        leaseDurationMs: Long,
    ): JobLease? = synchronized(lock) {
        require(ownerId.isNotBlank()) { "ownerId must not be blank" }
        require(leaseDurationMs > 0L) { "leaseDurationMs must be > 0" }
        val record = records[jobId] ?: return null
        if (record.state != JobState.QUEUED && record.state != JobState.WAITING) return null
        if (leases[jobId]?.isExpiredAt(nowMs) == false) return null
        val nextState = JobState.LEASED
        val expiresAt = saturatingAdd(nowMs, leaseDurationMs)
        val lease = JobLease(
            jobId = jobId,
            ownerId = ownerId,
            acquiredAtMs = nowMs,
            heartbeatAtMs = nowMs,
            expiresAtMs = expiresAt,
        )
        leases[jobId] = lease
        records[jobId] = record.copy(
            state = nextState,
            ownerId = ownerId,
            updatedAtMs = nowMs,
        )
        recordEventLocked(jobId, "lease_acquired", """{"ownerId":"$ownerId","expiresAtMs":$expiresAt}""", nowMs)
        lease
    }

    override suspend fun renewLease(
        jobId: String,
        ownerId: String,
        nowMs: Long,
        leaseDurationMs: Long,
    ): Boolean = synchronized(lock) {
        require(leaseDurationMs > 0L) { "leaseDurationMs must be > 0" }
        val record = records[jobId] ?: return false
        if (record.state.isTerminal) return false
        val lease = leases[jobId] ?: return false
        if (lease.ownerId != ownerId || lease.isExpiredAt(nowMs)) return false
        leases[jobId] = lease.copy(
            heartbeatAtMs = nowMs,
            expiresAtMs = saturatingAdd(nowMs, leaseDurationMs),
        )
        records[jobId] = record.copy(updatedAtMs = nowMs)
        true
    }

    override suspend fun releaseLease(jobId: String, ownerId: String): Boolean = synchronized(lock) {
        val lease = leases[jobId] ?: return false
        if (lease.ownerId != ownerId) return false
        leases.remove(jobId)
        true
    }

    override suspend fun getLease(jobId: String): JobLease? = synchronized(lock) { leases[jobId] }

    override suspend fun transitionState(
        jobId: String,
        expectedState: JobState,
        nextState: JobState,
        ownerId: String?,
        nowMs: Long,
        errorCode: String?,
        errorMessage: String?,
    ): Boolean = synchronized(lock) {
        if (!expectedState.canTransitionTo(nextState)) return false
        if (expectedState.isActiveExecution && ownerId == null) return false
        if (expectedState.isActiveExecution &&
            (nextState == JobState.RUNNING || nextState == JobState.SUCCEEDED || nextState == JobState.WAITING)
        ) {
            val held = leases[jobId] ?: return false
            if (held.ownerId != ownerId || held.expiresAtMs <= nowMs) return false
        }
        val current = records[jobId] ?: return false
        if (current.state != expectedState) return false
        if (ownerId != null && current.ownerId != null && current.ownerId != ownerId) return false
        if (ownerId != null && current.ownerId == null && expectedState.isActiveExecution) return false
        val startedAt = if (nextState == JobState.RUNNING) current.startedAtMs ?: nowMs else current.startedAtMs
        val finishedAt = if (nextState.isTerminal) nowMs else current.finishedAtMs
        records[jobId] = current.copy(
            state = nextState,
            ownerId = ownerId ?: current.ownerId,
            errorCode = errorCode ?: if (nextState == JobState.SUCCEEDED) null else current.errorCode,
            errorMessage = errorMessage ?: if (nextState == JobState.SUCCEEDED) null else current.errorMessage,
            startedAtMs = startedAt,
            finishedAtMs = finishedAt,
            updatedAtMs = nowMs,
        )
        if (nextState.isTerminal || nextState == JobState.WAITING) leases.remove(jobId)
        recordEventLocked(
            jobId,
            "state_${nextState.wireValue}",
            """{"from":"${expectedState.wireValue}","to":"${nextState.wireValue}"}""",
            nowMs,
        )
        true
    }

    override suspend fun cancelTree(
        rootJobId: String,
        reason: String,
        nowMs: Long,
    ): JobCancelReport = synchronized(lock) {
        val queue = ArrayDeque<String>()
        val visited = linkedSetOf<String>()
        val canceled = mutableListOf<String>()
        val terminal = mutableListOf<String>()
        if (rootJobId in records) {
            queue.addLast(rootJobId)
            visited.add(rootJobId)
        }
        while (queue.isNotEmpty()) {
            val currentId = queue.removeFirst()
            val row = records[currentId] ?: continue
            if (row.state.isTerminal) {
                terminal += currentId
            } else {
                records[currentId] = row.copy(
                    state = JobState.CANCELED,
                    errorCode = "CANCELED",
                    errorMessage = reason,
                    finishedAtMs = nowMs,
                    updatedAtMs = nowMs,
                )
                leases.remove(currentId)
                recordEventLocked(currentId, "job_canceled", """{"rootJobId":"$rootJobId"}""", nowMs)
                canceled += currentId
            }
            records.values
                .filter { it.parentJobId == currentId && it.id !in visited }
                .forEach { child ->
                    visited.add(child.id)
                    queue.addLast(child.id)
                }
        }
        JobCancelReport(
            rootJobId = rootJobId,
            canceledJobIds = canceled,
            alreadyTerminalIds = terminal,
            canceledAtMs = nowMs,
        )
    }

    override suspend fun recoverStaleLeases(
        nowMs: Long,
        domain: JobDomain?,
        activeOwnerId: String?,
    ): JobRecoveryReport = synchronized(lock) {
        val recoveredIds = mutableListOf<String>()
        val counts = linkedMapOf<JobDomain, Int>()
        records.values.toList().forEach { row ->
            if (domain != null && row.domain != domain) return@forEach
            if (!row.state.isActiveExecution) return@forEach
            val lease = leases[row.id]
            val foreignOwner = activeOwnerId != null && lease != null && lease.ownerId != activeOwnerId
            if (lease != null && !lease.isExpiredAt(nowMs) && !foreignOwner) return@forEach
            records[row.id] = row.copy(
                state = JobState.INTERRUPTED,
                errorCode = "STALE_LEASE_INTERRUPTED",
                errorMessage = "Job lease expired or missing after process interruption; not auto-replayed",
                finishedAtMs = nowMs,
                updatedAtMs = nowMs,
            )
            leases.remove(row.id)
            recordEventLocked(
                row.id,
                "job_interrupted_recovered",
                """{"hadLease":${lease != null},"previousState":"${row.state.wireValue}"}""",
                nowMs,
            )
            recoveredIds += row.id
            counts[row.domain] = (counts[row.domain] ?: 0) + 1
        }
        JobRecoveryReport(
            recoveredJobIds = recoveredIds,
            recoveredByDomain = counts,
            checkedAtMs = nowMs,
        )
    }

    override suspend fun appendEvent(
        jobId: String,
        eventType: String,
        payloadJson: String,
        nowMs: Long,
    ) {
        synchronized(lock) {
            if (jobId !in records) return
            recordEventLocked(jobId, eventType, payloadJson, nowMs)
        }
    }

    override suspend fun eventsFor(jobId: String): List<JobEvent> = synchronized(lock) {
        events.filter { it.jobId == jobId }
    }

    private fun recordEventLocked(jobId: String, eventType: String, payloadJson: String, nowMs: Long) {
        events += JobEvent(
            id = nextEventId++,
            jobId = jobId,
            eventType = eventType,
            payloadJson = payloadJson,
            createdAtMs = nowMs,
        )
    }

    private fun saturatingAdd(left: Long, right: Long): Long =
        if (right > 0L && left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right
}
