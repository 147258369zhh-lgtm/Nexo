package io.github.mangi.nexo.fork.meeting

import io.github.mangi.nexo.fork.jobs.jobKernelForContext
import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.fork.jobs.NexoJobKernel
import io.github.zhh_lgtm.nexo.kernel.api.JobCancelReport
import io.github.zhh_lgtm.nexo.kernel.api.JobDomain
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coroutine context carrier linking child meeting turns/workflow stages to their parent [JobKernel] job
 * (e.g., `task:<runId>` -> `meeting:<roomId>:<turnId>` -> `meeting-stage:<roomId>:<runId>:<stage>:<actor>`).
 */
internal class MeetingJobScopeElement(
    val jobId: String,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<MeetingJobScopeElement>
}

/**
 * Bridges Meeting Room turns, workflow stages, and specialist child executions into [NexoJobKernel]
 * for durable lease heartbeats, crash recovery, and atomic parent -> children cascading cancel.
 */
internal object MeetingJobBridge {
    private val cancelScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeRoomJobIds = ConcurrentHashMap<String, String>()
    @Volatile
    private var appContextRef: Context? = null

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

    fun activeTurnJobId(roomId: String): String? = activeRoomJobIds[roomId]

    suspend fun <T> withAttachedRuntimeRun(
        context: Context,
        roomId: String,
        runtimeRunId: String,
        onCancel: suspend () -> Unit,
        block: suspend () -> T,
    ): T {
        val app = context.applicationContext ?: context
        appContextRef = app
        val jobId = currentCoroutineContext()[MeetingJobScopeElement]?.jobId ?: activeRoomJobIds[roomId]
        val kernel = jobId?.let { jobKernelForContext(app) }
        if (jobId != null && kernel != null) kernel.attachRuntimeRunId(jobId, runtimeRunId)
        return try {
            block()
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                runCatching { kotlinx.coroutines.withTimeout(5_000L) { onCancel() } }
                    .onFailure { cancelled.addSuppressed(it) }
            }
            throw cancelled
        } finally {
            if (jobId != null && kernel != null) withContext(NonCancellable) {
                kernel.detachRuntimeRunId(jobId, runtimeRunId)
            }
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
        appContextRef = app
        val jobId = currentCoroutineContext()[MeetingJobScopeElement]?.jobId ?: activeRoomJobIds[roomId]
        val kernel = jobId?.let { jobKernelForContext(app) }
        if (jobId != null && kernel != null) kernel.attachRemoteBinding(jobId, agentId, remoteTaskId)
        return try {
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
        val app = context.applicationContext ?: context
        appContextRef = app
        val resolvedParent = parentJobId ?: currentCoroutineContext()[MeetingJobScopeElement]?.jobId
        val jobId = meetingTurnJobId(roomId, turnId)
        val kernel = jobKernelForContext(app)
        kernel.enqueueJob(
            jobId = jobId,
            domain = JobDomain.MEETING_TURN,
            subjectId = roomId,
            parentJobId = resolvedParent,
            idempotencyKey = jobId,
            metadataJson = """{"roomId":"$roomId","turnId":"$turnId"}""",
        )
        activeRoomJobIds[roomId] = jobId
        return try {
            kernel.runWithLeaseHeartbeat(jobId = jobId, leaseDurationMs = leaseDurationMs) {
                withContext(MeetingJobScopeElement(jobId)) {
                    val result = block(jobId)
                    kernel.markSucceeded(jobId)
                    result
                }
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                runCatching { kernel.cancelTree(jobId, reason = "meeting_turn_canceled") }
            }
            throw cancelled
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                runCatching {
                    kernel.markFailed(
                        jobId = jobId,
                        errorCode = failure.javaClass.simpleName,
                        errorMessage = failure.message?.take(240) ?: "Meeting turn failed",
                    )
                }
            }
            throw failure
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
        val app = context.applicationContext ?: context
        appContextRef = app
        val resolvedParent = parentJobId
            ?: currentCoroutineContext()[MeetingJobScopeElement]?.jobId
            ?: activeRoomJobIds[roomId]
        val kernel = jobKernelForContext(app)
        var currentAttempt = attempt.coerceAtLeast(1)
        var jobId = workflowStageJobId(roomId, workflowRunId, stageId, actorProfile, currentAttempt)
        var enqueued = false
        while (currentAttempt <= MAX_STAGE_JOB_ATTEMPTS) {
            jobId = workflowStageJobId(roomId, workflowRunId, stageId, actorProfile, currentAttempt)
            enqueued = kernel.enqueueJob(
                jobId = jobId,
                domain = JobDomain.MEETING_WORKFLOW_STAGE,
                subjectId = roomId,
                parentJobId = resolvedParent,
                idempotencyKey = null,
                metadataJson = """{"workflowRunId":"$workflowRunId","stageId":"$stageId","actor":"$actorProfile","attempt":$currentAttempt}""",
            )
            if (enqueued) break
            currentAttempt++
        }
        if (!enqueued) {
            return block(jobId)
        }
        return try {
            kernel.runWithLeaseHeartbeat(jobId = jobId, leaseDurationMs = leaseDurationMs) {
                withContext(MeetingJobScopeElement(jobId)) {
                    val result = block(jobId)
                    kernel.markSucceeded(jobId)
                    result
                }
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                runCatching { kernel.cancelTree(jobId, reason = "meeting_stage_canceled") }
            }
            throw cancelled
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                runCatching {
                    kernel.markFailed(
                        jobId = jobId,
                        errorCode = failure.javaClass.simpleName,
                        errorMessage = failure.message?.take(240) ?: "Meeting stage failed",
                    )
                }
            }
            throw failure
        }
    }

    suspend fun cancelRoomJobs(
        context: Context,
        roomId: String,
        reason: String = "meeting_stopped",
    ): List<JobCancelReport> {
        val app = context.applicationContext ?: context
        appContextRef = app
        val kernel = jobKernelForContext(app)
        val activeJobId = activeRoomJobIds.remove(roomId)
        val reports = mutableListOf<JobCancelReport>()
        if (activeJobId != null) {
            reports += kernel.cancelTree(activeJobId, reason)
        }
        reports += kernel.cancelSubject(JobDomain.MEETING_TURN, roomId, reason)
        reports += kernel.cancelSubject(JobDomain.MEETING_WORKFLOW_STAGE, roomId, reason)
        return reports
    }

    /** Non-suspending best-effort cancel trigger for [MeetingRunCoordinator.stop]. */
    fun requestCancelRoomJobs(roomId: String, reason: String = "meeting_stopped") {
        val jobId = activeRoomJobIds.remove(roomId)
        if (jobId != null) {
            NexoJobKernel.cancelLiveHandleSync(jobId, reason)
        }
        val app = appContextRef ?: return
        cancelScope.launch {
            try {
                val kernel = jobKernelForContext(app)
                if (jobId != null) {
                    kernel.cancelTree(jobId, reason)
                }
                kernel.cancelSubject(JobDomain.MEETING_TURN, roomId, reason)
                kernel.cancelSubject(JobDomain.MEETING_WORKFLOW_STAGE, roomId, reason)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AndroidAgentLogger.warn("MeetingJobBridge cancel failed: type=${failure.safeLogType()}")
            }
        }
    }

    private const val MAX_STAGE_JOB_ATTEMPTS = 16
}
