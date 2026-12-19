package io.github.mangi.nexo.fork.meeting

import android.content.Context
import io.github.mangi.nexo.fork.jobs.NexoJobKernel
import io.github.zhh_lgtm.nexo.kernel.api.JobDomain
import io.github.zhh_lgtm.nexo.kernel.api.JobState
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

private class MeetingJobScopeElement(
    val roomId: String,
    val jobId: String,
    val attempt: Int,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<MeetingJobScopeElement>
}

internal suspend fun currentStageAttempt(): Int = currentCoroutineContext()[MeetingJobScopeElement]?.attempt ?: 1

/** A turn exclusively owns its room. Stage and runtime bindings follow its coroutine context. */
open class MeetingJobs(private val kernelFor: (Context) -> NexoJobKernel) {
    private val activeRoomJobIds = ConcurrentHashMap<String, String>()

    fun meetingTurnJobId(roomId: String, turnId: String): String = "meeting:$roomId:$turnId"

    fun workflowStageJobId(
        roomId: String,
        workflowRunId: String,
        stageId: String,
        actorProfile: String,
        attempt: Int = 1,
    ): String {
        val base = "meeting-stage:$roomId:$workflowRunId:$stageId:$actorProfile"
        return if (attempt <= 1) base else "$base:attempt-$attempt"
    }

    private suspend fun parentFor(roomId: String): String? {
        val scope = currentCoroutineContext()[MeetingJobScopeElement]
        if (scope != null) {
            check(scope.roomId == roomId) { "Meeting job room mismatch" }
            return scope.jobId
        }
        return activeRoomJobIds[roomId]
    }

    suspend fun <T> withAttachedRuntimeRun(
        context: Context,
        roomId: String,
        runtimeRunId: String,
        onCancel: suspend () -> Unit,
        block: suspend () -> T,
    ): T {
        val app = context.applicationContext ?: context
        val jobId = parentFor(roomId)
        val kernel = jobId?.let { kernelFor(app) }
        if (jobId != null && kernel != null) kernel.attachRuntimeRunId(jobId, runtimeRunId)
        return try {
            currentCoroutineContext().ensureActive()
            block()
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                runCatching { kotlinx.coroutines.withTimeout(5_000L) { onCancel() } }
                    .onFailure { cancelled.addSuppressed(it) }
            }
            throw cancelled
        } finally {
            if (jobId != null && kernel != null) kernel.detachRuntimeRunId(jobId, runtimeRunId)
        }
    }

    suspend fun <T> withAttachedRemoteBinding(
        context: Context,
        roomId: String,
        agentId: String,
        remoteTaskId: String,
        block: suspend () -> T,
    ): T {
        val app = context.applicationContext ?: context
        val jobId = parentFor(roomId)
        val kernel = jobId?.let { kernelFor(app) }
        if (jobId != null && kernel != null) kernel.attachRemoteBinding(jobId, agentId, remoteTaskId)
        return try {
            currentCoroutineContext().ensureActive()
            block()
        } finally {
            if (jobId != null && kernel != null) kernel.detachRemoteBinding(jobId, agentId, remoteTaskId)
        }
    }

    suspend fun <T> withMeetingTurnJob(
        context: Context,
        roomId: String,
        turnId: String,
        parentJobId: String? = null,
        leaseDurationMs: Long = NexoJobKernel.DEFAULT_LEASE_DURATION_MS,
        block: suspend (String) -> T,
    ): T {
        val kernel = kernelFor(context.applicationContext ?: context)
        val parent = parentJobId ?: currentCoroutineContext()[MeetingJobScopeElement]?.jobId
        val jobId = meetingTurnJobId(roomId, turnId)
        check(activeRoomJobIds.putIfAbsent(roomId, jobId) == null) { "Meeting turn already active" }
        try {
            currentCoroutineContext().ensureActive()
            val queued = withContext(NonCancellable) {
                kernel.enqueueJob(
                    jobId = jobId,
                    domain = JobDomain.MEETING_TURN,
                    subjectId = roomId,
                    parentJobId = parent,
                    idempotencyKey = jobId,
                    metadataJson = JSONObject().put("roomId", roomId).put("turnId", turnId).toString(),
                )
            }
            check(queued) { "Meeting turn already recorded" }
            return runEnqueued(kernel, roomId, jobId, parent, leaseDurationMs, "turn", block)
        } finally {
            activeRoomJobIds.remove(roomId, jobId)
        }
    }

    suspend fun <T> withWorkflowStageJob(
        context: Context,
        roomId: String,
        workflowRunId: String,
        stageId: String,
        actorProfile: String,
        parentJobId: String? = null,
        leaseDurationMs: Long = NexoJobKernel.DEFAULT_LEASE_DURATION_MS,
        attempt: Int = 1,
        block: suspend (String) -> T,
    ): T {
        val kernel = kernelFor(context.applicationContext ?: context)
        val parent = parentJobId ?: parentFor(roomId)
        for (number in attempt.coerceAtLeast(1)..16) {
            currentCoroutineContext().ensureActive()
            val jobId = workflowStageJobId(roomId, workflowRunId, stageId, actorProfile, number)
            val queued = withContext(NonCancellable) {
                kernel.enqueueJob(
                    jobId = jobId,
                    domain = JobDomain.MEETING_WORKFLOW_STAGE,
                    subjectId = roomId,
                    parentJobId = parent,
                    metadataJson = JSONObject().put("workflowRunId", workflowRunId).put("stageId", stageId)
                        .put("actor", actorProfile).put("attempt", number).toString(),
                )
            }
            if (queued) return runEnqueued(kernel, roomId, jobId, parent, leaseDurationMs, "stage", block, number)
            check(kernel.store.get(jobId)?.state?.isTerminal == true) { "Meeting stage already active or not recorded" }
        }
        error("Meeting stage attempts exhausted")
    }

    private suspend fun <T> runEnqueued(
        kernel: NexoJobKernel,
        roomId: String,
        jobId: String,
        parent: String?,
        leaseDurationMs: Long,
        kind: String,
        block: suspend (String) -> T,
        attempt: Int = 1,
    ): T {
        try {
            currentCoroutineContext().ensureActive()
            if (parent != null && kernel.store.get(parent)?.state?.isTerminal == true) {
                throw CancellationException("Meeting parent already settled")
            }
            return kernel.runWithLeaseHeartbeat(jobId, leaseDurationMs) {
                withContext(MeetingJobScopeElement(roomId, jobId, attempt)) {
                    currentCoroutineContext().ensureActive()
                    val result = block(jobId)
                    currentCoroutineContext().ensureActive()
                    val settled = when (val outcome: Any? = result) {
                        false, MeetingTurnOutcome.REJECTED -> kernel.markFailed(jobId, "REJECTED", "Meeting turn rejected")
                        is MeetingWorkflowArtifact -> if (outcome.succeeded) kernel.markSucceeded(jobId)
                            else kernel.markFailed(jobId, "STAGE_FAILED", "Meeting stage failed")
                        else -> kernel.markSucceeded(jobId)
                    }
                    if (!settled) {
                        if (kernel.store.get(jobId)?.state == JobState.CANCELED) {
                            throw CancellationException("Meeting job canceled")
                        }
                        error("Meeting job settlement failed")
                    }
                    result
                }
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                try {
                    if (failure is CancellationException || failure is InterruptedException ||
                        failure is io.github.zhh_lgtm.nexo.run.RunStopSignal) {
                        kernel.cancelTree(jobId, reason = "meeting_${kind}_canceled")
                    } else if (!kernel.markFailed(jobId, failure.javaClass.simpleName, "Meeting $kind failed")) {
                        check(kernel.store.get(jobId)?.state?.isTerminal == true) { "Meeting job still active" }
                    }
                } catch (cleanup: Throwable) {
                    if (cleanup !== failure) failure.addSuppressed(cleanup)
                }
            }
            throw failure
        }
    }

    /** Capture immutable ids before releasing room admission. A later turn must never be canceled. */
    internal suspend fun snapshotCancellation(context: Context, roomId: String): suspend () -> Boolean {
        return snapshotCancellation(kernelFor(context.applicationContext ?: context), roomId)
    }

    internal suspend fun snapshotCancellation(kernel: NexoJobKernel, roomId: String): suspend () -> Boolean {
        val ids = linkedSetOf<String>()
        activeRoomJobIds[roomId]?.let(ids::add)
        listOf(JobDomain.MEETING_TURN, JobDomain.MEETING_WORKFLOW_STAGE).forEach { domain ->
            kernel.store.listByDomainAndSubject(domain, roomId, activeOnly = true).mapTo(ids) { it.id }
        }
        return {
            var canceled = false
            ids.forEach { id ->
                if (kernel.cancelTree(id, reason = "meeting_stopped").totalCanceled > 0) canceled = true
            }
            canceled
        }
    }
}
