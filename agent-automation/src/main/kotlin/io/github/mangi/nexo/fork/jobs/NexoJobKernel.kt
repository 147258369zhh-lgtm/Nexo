package io.github.mangi.nexo.fork.jobs

import androidx.annotation.VisibleForTesting
import io.github.zhh_lgtm.nexo.kernel.api.JobCancelReport
import io.github.zhh_lgtm.nexo.kernel.api.JobDomain
import io.github.zhh_lgtm.nexo.kernel.api.JobEvent
import io.github.zhh_lgtm.nexo.kernel.api.JobKernelStore
import io.github.zhh_lgtm.nexo.kernel.api.JobLease
import io.github.zhh_lgtm.nexo.kernel.api.JobRecord
import io.github.zhh_lgtm.nexo.kernel.api.JobRecoveryReport
import io.github.zhh_lgtm.nexo.kernel.api.JobState
import io.github.zhh_lgtm.nexo.kernel.api.JobWakeupTier
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class RoomJobKernelStore(
    private val dao: JobKernelDao,
) : JobKernelStore {
    override suspend fun enqueue(record: JobRecord): Boolean = dao.enqueueAtomic(record.toEntity())

    override suspend fun get(jobId: String): JobRecord? = dao.record(jobId)?.toContract()

    override suspend fun childrenOf(parentJobId: String): List<JobRecord> =
        dao.childrenOf(parentJobId).map { it.toContract() }

    override suspend fun listByDomainAndSubject(
        domain: JobDomain,
        subjectId: String,
        activeOnly: Boolean,
    ): List<JobRecord> =
        if (activeOnly) {
            dao.activeRecordsForSubject(domain.wireValue, subjectId).map { it.toContract() }
        } else {
            dao.recordsForSubject(domain.wireValue, subjectId).map { it.toContract() }
        }

    override suspend fun acquireLease(
        jobId: String,
        ownerId: String,
        nowMs: Long,
        leaseDurationMs: Long,
    ): JobLease? = dao.acquireLeaseAtomic(jobId, ownerId, nowMs, leaseDurationMs)

    override suspend fun renewLease(
        jobId: String,
        ownerId: String,
        nowMs: Long,
        leaseDurationMs: Long,
    ): Boolean = dao.renewLeaseAtomic(jobId, ownerId, nowMs, leaseDurationMs)

    override suspend fun releaseLease(jobId: String, ownerId: String): Boolean =
        dao.deleteLeaseForOwner(jobId, ownerId) > 0

    override suspend fun getLease(jobId: String): JobLease? = dao.lease(jobId)?.toContract()

    override suspend fun transitionState(
        jobId: String,
        expectedState: JobState,
        nextState: JobState,
        ownerId: String?,
        nowMs: Long,
        errorCode: String?,
        errorMessage: String?,
    ): Boolean = dao.transitionStateAtomic(
        jobId = jobId,
        expectedState = expectedState,
        nextState = nextState,
        ownerId = ownerId,
        nowMs = nowMs,
        errorCode = errorCode,
        errorMessage = errorMessage,
    )

    override suspend fun cancelTree(
        rootJobId: String,
        reason: String,
        nowMs: Long,
    ): JobCancelReport = dao.cancelTreeAtomic(rootJobId, reason, nowMs)

    override suspend fun recoverStaleLeases(
        nowMs: Long,
        domain: JobDomain?,
        activeOwnerId: String?,
    ): JobRecoveryReport = dao.recoverStaleLeasesAtomic(nowMs, domain, activeOwnerId)

    override suspend fun appendEvent(
        jobId: String,
        eventType: String,
        payloadJson: String,
        nowMs: Long,
    ) {
        if (dao.record(jobId) == null) return
        dao.insertEvent(
            JobEventEntity(
                jobId = jobId,
                eventType = eventType,
                payloadJson = payloadJson,
                createdAt = nowMs,
            ),
        )
    }

    override suspend fun eventsFor(jobId: String): List<JobEvent> =
        dao.eventsFor(jobId).map { it.toContract() }
}

data class JobCancellationHandle(
    val coroutineJob: Job? = null,
    @Volatile var runtimeRunId: String? = null,
    @Volatile var remoteAgentId: String? = null,
    @Volatile var remoteTaskId: String? = null,
    val onCancel: (suspend () -> Unit)? = null,
    val runtimeRunIds: MutableSet<String> = ConcurrentHashMap.newKeySet(),
    val remoteBindings: MutableSet<Pair<String, String>> = ConcurrentHashMap.newKeySet(),
)

/**
 * Shared durable JobKernel coordinator powering Tasks, Meeting Room turns/stages, and Subagents.
 *
 * All durable state changes use CAS transitions and lease heartbeats; cascading cancellation
 * commits the DB fence first, then tears down live coroutine jobs, local runtime runs, and
 * remote A2A bindings across the entire parent -> children job tree.
 */
class NexoJobKernel(
    val store: JobKernelStore,
    val ownerId: String = DEFAULT_PROCESS_OWNER_ID,
    private val clock: () -> Long = System::currentTimeMillis,
    private val runtimeCanceller: suspend (String) -> Unit = {},
    private val remoteCanceller: suspend (String, String) -> Unit = { _, _ -> },
    private val reportFailure: (String, Exception) -> Unit = { action, error ->
        android.util.Log.w("JobKernel", "$action: ${error.javaClass.simpleName}")
    },
    private val handleRegistry: ConcurrentHashMap<String, JobCancellationHandle> = liveHandles,
) {
    suspend fun enqueueJob(
        jobId: String,
        domain: JobDomain,
        subjectId: String,
        parentJobId: String? = null,
        idempotencyKey: String? = null,
        wakeupTier: JobWakeupTier? = null,
        metadataJson: String = "{}",
    ): Boolean {
        val now = clock()
        return store.enqueue(
            JobRecord(
                id = jobId,
                domain = domain,
                subjectId = subjectId,
                parentJobId = parentJobId,
                idempotencyKey = idempotencyKey,
                state = JobState.QUEUED,
                wakeupTier = wakeupTier,
                metadataJson = metadataJson,
                createdAtMs = now,
                updatedAtMs = now,
            ),
        )
    }

    suspend fun startLeasedJob(
        jobId: String,
        leaseDurationMs: Long = DEFAULT_LEASE_DURATION_MS,
        handle: JobCancellationHandle? = null,
    ): Boolean = lifecycleLock(jobId).withLock {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        if (handleRegistry.containsKey(jobId)) return@withLock false
        withContext(NonCancellable) {
            val now = clock()
            val lease = store.acquireLease(jobId, ownerId, now, leaseDurationMs) ?: return@withContext false
            var installed = false
            var started = false
            try {
                caller.ensureActive()
                if (handle != null) {
                    if (handleRegistry.putIfAbsent(jobId, handle) != null) return@withContext false
                    installed = true
                }
                started = store.transitionState(jobId, JobState.LEASED, JobState.RUNNING, lease.ownerId, clock())
                started
            } finally {
                if (!started) {
                    if (installed && handle != null) removeIfCurrent(jobId, handle)
                    releaseOwnedLease(jobId)
                }
            }
        }
    }

    private suspend fun releaseOwnedLease(jobId: String) {
        try {
            store.releaseLease(jobId, ownerId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            reportFailure("JobKernel lease release failed", error)
        }
    }

    suspend fun <T> runWithLeaseHeartbeat(
        jobId: String,
        leaseDurationMs: Long = DEFAULT_LEASE_DURATION_MS,
        onCancel: (suspend () -> Unit)? = null,
        block: suspend (JobCancellationHandle) -> T,
    ): T = coroutineScope {
        val executionJob = coroutineContext[Job]
        val handle = JobCancellationHandle(coroutineJob = executionJob, onCancel = onCancel)
        check(startLeasedJob(jobId, leaseDurationMs, handle)) {
            "Unable to acquire lease for job $jobId"
        }
        val heartbeatInterval = (leaseDurationMs / 3L).coerceAtLeast(10L)
        val heartbeat = launch(Dispatchers.IO) {
            while (isActive) {
                delay(heartbeatInterval)
                val keepAlive = lifecycleLock(jobId).withLock {
                    if (handleRegistry[jobId] !== handle) return@withLock false
                    if (store.renewLease(jobId, ownerId, clock(), leaseDurationMs)) return@withLock true
                    val state = store.get(jobId)?.state
                    if (handleRegistry[jobId] === handle && state != JobState.WAITING &&
                        state != JobState.SUCCEEDED && state != JobState.FAILED
                    ) {
                        executionJob?.cancel(CancellationException("Job lease lost: $jobId"))
                    }
                    false
                }
                if (!keepAlive) return@launch
            }
        }
        try {
            currentCoroutineContext().ensureActive()
            block(handle)
        } finally {
            withContext(NonCancellable) {
                try {
                    heartbeat.cancelAndJoin()
                } finally {
                    lifecycleLock(jobId).withLock {
                        if (removeIfCurrent(jobId, handle)) releaseOwnedLease(jobId)
                    }
                }
            }
        }
    }

    fun registerLiveHandle(jobId: String, handle: JobCancellationHandle) {
        handleRegistry[jobId] = handle
    }

    fun unregisterLiveHandle(jobId: String, handle: JobCancellationHandle? = null) {
        if (handle == null) {
            handleRegistry.remove(jobId)
        } else {
            removeIfCurrent(jobId, handle)
        }
    }

    private fun removeIfCurrent(jobId: String, handle: JobCancellationHandle): Boolean {
        var removed = false
        handleRegistry.computeIfPresent(jobId) { _, current ->
            if (current === handle) {
                removed = true
                null
            } else current
        }
        return removed
    }

    fun attachRuntimeRunId(jobId: String, runtimeRunId: String) {
        if (runtimeRunId.isBlank()) return
        handleRegistry.computeIfPresent(jobId) { _, it ->
            it.runtimeRunId = runtimeRunId
            it.runtimeRunIds.add(runtimeRunId)
            it
        }
    }

    fun detachRuntimeRunId(jobId: String, runtimeRunId: String) {
        handleRegistry.computeIfPresent(jobId) { _, it ->
            it.runtimeRunIds.remove(runtimeRunId)
            if (it.runtimeRunId == runtimeRunId) it.runtimeRunId = it.runtimeRunIds.firstOrNull()
            it
        }
    }

    fun attachRemoteBinding(jobId: String, agentId: String, remoteTaskId: String) {
        if (agentId.isBlank() || remoteTaskId.isBlank()) return
        handleRegistry.computeIfPresent(jobId) { _, it ->
            it.remoteAgentId = agentId
            it.remoteTaskId = remoteTaskId
            it.remoteBindings.add(agentId to remoteTaskId)
            it
        }
    }

    fun detachRemoteBinding(jobId: String, agentId: String, remoteTaskId: String) {
        handleRegistry.computeIfPresent(jobId) { _, it ->
            it.remoteBindings.remove(agentId to remoteTaskId)
            if (it.remoteAgentId == agentId && it.remoteTaskId == remoteTaskId) {
                val next = it.remoteBindings.firstOrNull()
                it.remoteAgentId = next?.first
                it.remoteTaskId = next?.second
            }
            it
        }
    }

    suspend fun markSucceeded(jobId: String): Boolean = finishActive(jobId, JobState.SUCCEEDED)

    suspend fun markFailed(jobId: String, errorCode: String, errorMessage: String): Boolean =
        finishActive(jobId, JobState.FAILED, errorCode, errorMessage)

    suspend fun markWaiting(jobId: String): Boolean = lifecycleLock(jobId).withLock {
        val current = store.get(jobId) ?: return false
        if (current.state.isTerminal || current.state == JobState.WAITING) return current.state == JobState.WAITING
        val handle = handleRegistry[jobId]
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            val moved = store.transitionState(jobId, current.state, JobState.WAITING, ownerId, clock())
            if (moved && handle != null) removeIfCurrent(jobId, handle)
            moved
        }
    }

    suspend fun cancelTree(rootJobId: String, reason: String = "canceled"): JobCancelReport {
        val report = store.cancelTree(rootJobId, reason, clock())
        cancelLiveHandles(report.canceledJobIds, reason)
        return report
    }

    suspend fun cancelSubject(
        domain: JobDomain,
        subjectId: String,
        reason: String = "subject_canceled",
    ): List<JobCancelReport> {
        val active = store.listByDomainAndSubject(domain, subjectId, activeOnly = true)
        return active.map { record -> cancelTree(record.id, reason) }
    }

    suspend fun recoverStaleLeases(domain: JobDomain? = null): JobRecoveryReport {
        val report = store.recoverStaleLeases(clock(), domain, activeOwnerId = ownerId)
        cancelLiveHandles(report.recoveredJobIds, "lease_expired")
        return report
    }

    private suspend fun finishActive(
        jobId: String,
        terminal: JobState,
        errorCode: String? = null,
        errorMessage: String? = null,
    ): Boolean {
        val current = store.get(jobId) ?: return false
        if (current.state.isTerminal) return false
        val ok = store.transitionState(
            jobId = jobId,
            expectedState = current.state,
            nextState = terminal,
            ownerId = ownerId,
            nowMs = clock(),
            errorCode = errorCode,
            errorMessage = errorMessage,
        )
        if (ok) {
            handleRegistry.remove(jobId)
        }
        return ok
    }

    private suspend fun cancelLiveHandles(jobIds: List<String>, reason: String) {
        // Detach the entire committed tree before canceling a parent can run a child's finally.
        // Removal serializes with attach/detach and freezes the backend IDs for this attempt.
        val handles = jobIds.mapNotNull { handleRegistry.remove(it) }
        val runtimeIds = linkedSetOf<String>()
        val remotes = linkedSetOf<Pair<String, String>>()
        for (handle in handles) {
            handle.runtimeRunId?.takeIf(String::isNotBlank)?.let(runtimeIds::add)
            handle.runtimeRunIds.filterTo(runtimeIds, String::isNotBlank)
            val agentId = handle.remoteAgentId
            val remoteTaskId = handle.remoteTaskId
            if (!agentId.isNullOrBlank() && !remoteTaskId.isNullOrBlank()) remotes.add(agentId to remoteTaskId)
            handle.remoteBindings.filterTo(remotes) { (a, t) -> a.isNotBlank() && t.isNotBlank() }
        }
        handles.forEach { it.coroutineJob?.cancel(CancellationException(reason)) }
        for (id in runtimeIds) {
            cancelBackend("JobKernel runtime cancel failed") { runtimeCanceller(id) }
        }
        for ((agent, task) in remotes) {
            cancelBackend("JobKernel remote cancel failed") { remoteCanceller(agent, task) }
        }
        for (handle in handles) {
            handle.onCancel?.let { cancelBackend("JobKernel custom cancel hook failed", it) }
        }
    }

    private suspend fun cancelBackend(action: String, cancel: suspend () -> Unit) {
        try {
            cancel()
        } catch (error: Exception) {
            // A single backend timing out must not orphan the remaining committed cancellations.
            currentCoroutineContext().ensureActive()
            reportFailure(action, error)
        }
    }

    companion object {
        const val DEFAULT_LEASE_DURATION_MS: Long = 10L * 60L * 1_000L
        private val DEFAULT_PROCESS_OWNER_ID: String = "nexo-kernel-${UUID.randomUUID()}"
        // Coordinators share a process owner. Serialize lease acquisition with WAITING handoff.
        private val lifecycleLocks = Array(64) { Mutex() }
        private fun lifecycleLock(id: String) = lifecycleLocks[id.hashCode() and (lifecycleLocks.size - 1)]
        private val liveHandles = ConcurrentHashMap<String, JobCancellationHandle>()

        fun cancelLiveHandleSync(jobId: String, reason: String = "canceled"): Boolean {
            // Keep the handle registered so the follow-up async cancelTree(...) can still invoke
            // runtimeCanceller and remoteCanceller for attached backend runs.
            val handle = liveHandles[jobId] ?: return false
            handle.coroutineJob?.cancel(CancellationException(reason))
            return true
        }

        @VisibleForTesting
        fun clearLiveHandlesForTests() {
            liveHandles.clear()
        }
    }
}
