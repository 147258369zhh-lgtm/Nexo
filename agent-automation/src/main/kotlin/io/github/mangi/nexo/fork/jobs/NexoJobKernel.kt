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
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    ): Boolean {
        val now = clock()
        val lease = store.acquireLease(jobId, ownerId, now, leaseDurationMs) ?: return false
        val current = store.get(jobId) ?: return false
        val moved = when (current.state) {
            JobState.LEASED -> store.transitionState(
                jobId = jobId,
                expectedState = JobState.LEASED,
                nextState = JobState.RUNNING,
                ownerId = lease.ownerId,
                nowMs = now,
            )
            JobState.RUNNING -> current.ownerId == lease.ownerId
            else -> false
        }
        if (moved && handle != null) {
            handleRegistry[jobId] = handle
        }
        return moved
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
                val renewed = store.renewLease(jobId, ownerId, clock(), leaseDurationMs)
                if (!renewed) {
                    executionJob?.cancel(CancellationException("Job lease lost: $jobId"))
                    return@launch
                }
            }
        }
        try {
            block(handle)
        } finally {
            heartbeat.cancelAndJoin()
            handleRegistry.remove(jobId, handle)
            withContext(NonCancellable) {
                runCatching { store.releaseLease(jobId, ownerId) }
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
            handleRegistry.remove(jobId, handle)
        }
    }

    fun attachRuntimeRunId(jobId: String, runtimeRunId: String) {
        if (runtimeRunId.isBlank()) return
        handleRegistry[jobId]?.let {
            it.runtimeRunId = runtimeRunId
            it.runtimeRunIds.add(runtimeRunId)
        }
    }

    fun detachRuntimeRunId(jobId: String, runtimeRunId: String) {
        handleRegistry[jobId]?.let {
            it.runtimeRunIds.remove(runtimeRunId)
            if (it.runtimeRunId == runtimeRunId) it.runtimeRunId = it.runtimeRunIds.firstOrNull()
        }
    }

    fun attachRemoteBinding(jobId: String, agentId: String, remoteTaskId: String) {
        if (agentId.isBlank() || remoteTaskId.isBlank()) return
        handleRegistry[jobId]?.let {
            it.remoteAgentId = agentId
            it.remoteTaskId = remoteTaskId
            it.remoteBindings.add(agentId to remoteTaskId)
        }
    }

    fun detachRemoteBinding(jobId: String, agentId: String, remoteTaskId: String) {
        handleRegistry[jobId]?.let {
            it.remoteBindings.remove(agentId to remoteTaskId)
            if (it.remoteAgentId == agentId && it.remoteTaskId == remoteTaskId) {
                val next = it.remoteBindings.firstOrNull()
                it.remoteAgentId = next?.first
                it.remoteTaskId = next?.second
            }
        }
    }

    suspend fun markSucceeded(jobId: String): Boolean = finishActive(jobId, JobState.SUCCEEDED)

    suspend fun markFailed(jobId: String, errorCode: String, errorMessage: String): Boolean =
        finishActive(jobId, JobState.FAILED, errorCode, errorMessage)

    suspend fun markWaiting(jobId: String): Boolean {
        val current = store.get(jobId) ?: return false
        if (current.state.isTerminal || current.state == JobState.WAITING) return current.state == JobState.WAITING
        return store.transitionState(
            jobId = jobId,
            expectedState = current.state,
            nextState = JobState.WAITING,
            ownerId = ownerId,
            nowMs = clock(),
        )
    }

    suspend fun cancelTree(rootJobId: String, reason: String = "canceled"): JobCancelReport {
        val report = store.cancelTree(rootJobId, reason, clock())
        report.canceledJobIds.forEach { canceledId ->
            cancelLiveHandle(canceledId, reason)
        }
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

    suspend fun recoverStaleLeases(domain: JobDomain? = null): JobRecoveryReport =
        store.recoverStaleLeases(clock(), domain, activeOwnerId = ownerId)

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
            ownerId = if (current.ownerId == ownerId) ownerId else null,
            nowMs = clock(),
            errorCode = errorCode,
            errorMessage = errorMessage,
        )
        if (ok) {
            handleRegistry.remove(jobId)
        }
        return ok
    }

    private suspend fun cancelLiveHandle(jobId: String, reason: String) {
        val handle = handleRegistry.remove(jobId) ?: return
        handle.coroutineJob?.cancel(CancellationException(reason))
        val runtimeIds = linkedSetOf<String>().apply {
            handle.runtimeRunId?.takeIf(String::isNotBlank)?.let(::add)
            handle.runtimeRunIds.filterTo(this, String::isNotBlank)
        }
        runtimeIds.forEach { runtimeId ->
            try {
                runtimeCanceller(runtimeId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                reportFailure("JobKernel runtime cancel failed", error)
            }
        }
        val remotes = linkedSetOf<Pair<String, String>>().apply {
            val agentId = handle.remoteAgentId
            val remoteTaskId = handle.remoteTaskId
            if (!agentId.isNullOrBlank() && !remoteTaskId.isNullOrBlank()) add(agentId to remoteTaskId)
            handle.remoteBindings.filterTo(this) { (a, t) -> a.isNotBlank() && t.isNotBlank() }
        }
        remotes.forEach { (agentId, remoteTaskId) ->
            try {
                remoteCanceller(agentId, remoteTaskId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                reportFailure("JobKernel remote cancel failed", error)
            }
        }
        handle.onCancel?.let { hook ->
            try {
                hook()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                reportFailure("JobKernel custom cancel hook failed", error)
            }
        }
    }

    companion object {
        const val DEFAULT_LEASE_DURATION_MS: Long = 10L * 60L * 1_000L
        private val DEFAULT_PROCESS_OWNER_ID: String = "nexo-kernel-${UUID.randomUUID()}"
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
