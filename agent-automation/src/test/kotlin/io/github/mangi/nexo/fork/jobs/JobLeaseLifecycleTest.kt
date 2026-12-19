package io.github.mangi.nexo.fork.jobs

import io.github.zhh_lgtm.nexo.kernel.api.InMemoryJobKernelStore
import io.github.zhh_lgtm.nexo.kernel.api.JobDomain
import io.github.zhh_lgtm.nexo.kernel.api.JobKernelStore
import io.github.zhh_lgtm.nexo.kernel.api.JobState
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class JobLeaseLifecycleTest {
    private val store = InMemoryJobKernelStore()
    private val handles = ConcurrentHashMap<String, JobCancellationHandle>()
    private val kernel = NexoJobKernel(store, "process", clock = { 1_000 }, handleRegistry = handles)

    @Test fun parentCancellationReleasesHeartbeatAndPreventsUnconfirmedReplay() = runBlocking {
        assertTrue(kernel.enqueueJob("job", JobDomain.MEETING_TURN, "subject"))
        val entered = CompletableDeferred<Unit>()
        val job = launch {
            kernel.runWithLeaseHeartbeat("job") {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        withTimeout(3_000) { entered.await() }
        assertFalse(kernel.startLeasedJob("job"))
        assertFalse(NexoJobKernel(store, "other").markSucceeded("job"))
        job.cancelAndJoin()
        assertNull(store.getLease("job"))
        assertTrue(handles.isEmpty())
        assertFalse(kernel.startLeasedJob("job"))
        assertEquals(listOf("job"), kernel.recoverStaleLeases().recoveredJobIds)
    }

    @Test fun parentCleanupCannotDropChildBindingsAndBackendTimeoutDoesNotStopRemainingCancellations() = runBlocking {
        val canceled = mutableListOf<String>()
        val failures = mutableListOf<Exception>()
        val parent = kotlinx.coroutines.Job()
        val child = kotlinx.coroutines.Job()
        val instance = NexoJobKernel(
            store, "process", clock = { 1_000 }, handleRegistry = handles,
            runtimeCanceller = { canceled += it },
            remoteCanceller = { agent, task ->
                check(child.isCancelled) { "All jobs must stop before backend I/O" }
                if (task == "timeout") withTimeout(10) { awaitCancellation() }
                canceled += "$agent/$task"
            },
            reportFailure = { _, error -> failures += error },
        )
        assertTrue(instance.enqueueJob("parent", JobDomain.MEETING_TURN, "subject"))
        assertTrue(instance.enqueueJob("child", JobDomain.MEETING_WORKFLOW_STAGE, "subject", parentJobId = "parent"))
        assertTrue(instance.startLeasedJob("parent", handle = JobCancellationHandle(parent)))
        assertTrue(instance.startLeasedJob("child", handle = JobCancellationHandle(child, onCancel = { canceled += "hook" })))
        instance.attachRemoteBinding("parent", "peer", "timeout")
        instance.attachRuntimeRunId("child", "runtime")
        instance.attachRemoteBinding("child", "peer", "task")
        parent.invokeOnCompletion {
            instance.detachRuntimeRunId("child", "runtime")
            instance.detachRemoteBinding("child", "peer", "task")
            instance.unregisterLiveHandle("child")
        }
        assertEquals(2, instance.cancelTree("parent").totalCanceled)
        assertTrue(parent.isCancelled)
        assertTrue(child.isCancelled)
        assertTrue(handles.isEmpty())
        assertEquals(listOf("runtime", "peer/task", "hook"), canceled)
        assertTrue(failures.single() is kotlinx.coroutines.TimeoutCancellationException)
        assertEquals(0, instance.cancelTree("parent").totalCanceled)
        assertEquals(3, canceled.size)
    }

    @Test fun failedStartReleasesBothLeaseAndHandle() = runBlocking {
        val failed = object : JobKernelStore by store {
            override suspend fun transitionState(
                jobId: String, expectedState: JobState, nextState: JobState, ownerId: String?,
                nowMs: Long, errorCode: String?, errorMessage: String?,
            ): Boolean = error("storage offline")
        }
        val other = NexoJobKernel(failed, "process", clock = { 1_000 }, handleRegistry = handles)
        assertTrue(other.enqueueJob("job", JobDomain.MEETING_TURN, "subject"))
        val result = runCatching { other.startLeasedJob("job", handle = JobCancellationHandle()) }
        assertEquals("storage offline", result.exceptionOrNull()?.message)
        assertNull(store.getLease("job"))
        assertTrue(handles.isEmpty())
    }

    @Test fun waitingCanResumeAndEqualStaleHandleCannotRemoveReplacement() = runBlocking {
        assertTrue(kernel.enqueueJob("job", JobDomain.SCHEDULED_TASK, "subject"))
        assertTrue(kernel.startLeasedJob("job", handle = JobCancellationHandle()))
        assertTrue(kernel.markWaiting("job"))
        assertNull(store.getLease("job"))
        assertTrue(handles.isEmpty())
        val next = JobCancellationHandle()
        assertTrue(kernel.startLeasedJob("job", handle = next))
        kernel.unregisterLiveHandle("job", next.copy())
        assertSame(next, handles["job"])
        assertTrue(kernel.markSucceeded("job"))
    }

    @Test fun expiredLeaseCannotStartWaitOrDeclareSuccess() = runBlocking {
        assertTrue(kernel.enqueueJob("job", JobDomain.SCHEDULED_TASK, "subject"))
        checkNotNull(store.acquireLease("job", "process", 1_000, 100))
        assertFalse(store.transitionState("job", JobState.LEASED, JobState.RUNNING, "process", 1_100))
        assertTrue(store.transitionState("job", JobState.LEASED, JobState.RUNNING, "process", 1_099))
        assertFalse(store.transitionState("job", JobState.RUNNING, JobState.SUCCEEDED, "process", 1_100))
        assertFalse(store.transitionState("job", JobState.RUNNING, JobState.WAITING, "process", 1_100))
        assertTrue(store.transitionState("job", JobState.RUNNING, JobState.INTERRUPTED, "process", 1_100))
    }

    @Test fun completedExecutionIsNotCancelledByLateRenewal() = runBlocking {
        val renewing = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        val late = object : JobKernelStore by store {
            override suspend fun renewLease(
                jobId: String, ownerId: String, nowMs: Long, leaseDurationMs: Long,
            ): Boolean {
                renewing.complete(Unit)
                resume.await()
                return store.renewLease(jobId, ownerId, nowMs, leaseDurationMs).also { returned.complete(Unit) }
            }
        }
        val instance = NexoJobKernel(late, "process", clock = { 1_000 }, handleRegistry = handles)
        assertTrue(instance.enqueueJob("job", JobDomain.MEETING_TURN, "subject"))
        withTimeout(3_000) {
            instance.runWithLeaseHeartbeat("job", leaseDurationMs = 60) {
                renewing.await()
                assertTrue(instance.markSucceeded("job"))
                resume.complete(Unit)
                returned.await()
            }
        }
        assertEquals(JobState.SUCCEEDED, store.get("job")?.state)
        assertTrue(handles.isEmpty())
    }

    @Test fun unsuccessfulReleaseIsReportedWithoutLosingBlockFailure() = runBlocking {
        val failed = object : JobKernelStore by store {
            override suspend fun releaseLease(jobId: String, ownerId: String): Boolean = error("release failed")
        }
        var reported: Exception? = null
        val other = NexoJobKernel(
            failed, "process", clock = { 1_000 }, reportFailure = { _, ex -> reported = ex }, handleRegistry = handles,
        )
        assertTrue(other.enqueueJob("job", JobDomain.MEETING_TURN, "subject"))
        val result = runCatching { other.runWithLeaseHeartbeat("job") { error("caller failed") } }
        assertEquals("caller failed", result.exceptionOrNull()?.message)
        assertEquals("release failed", reported?.message)
        assertTrue(handles.isEmpty())
    }
}
