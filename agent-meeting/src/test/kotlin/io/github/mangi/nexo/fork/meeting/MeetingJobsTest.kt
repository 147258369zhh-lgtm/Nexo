package io.github.mangi.nexo.fork.meeting

import io.github.mangi.nexo.fork.jobs.NexoJobKernel
import io.github.zhh_lgtm.nexo.kernel.api.InMemoryJobKernelStore
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.Assert.assertTrue
import io.github.zhh_lgtm.nexo.kernel.api.JobDomain
import io.github.zhh_lgtm.nexo.kernel.api.JobState
import kotlinx.coroutines.runBlocking

class MeetingJobsTest {
    @Test fun stageAttemptOnePreservesTheDurableIdentityAndRetriesAreDistinct() {
        val jobs = MeetingJobs { NexoJobKernel(InMemoryJobKernelStore()) }
        assertEquals("meeting-stage:r:w:s:a", jobs.workflowStageJobId("r", "w", "s", "a"))
        assertEquals("meeting-stage:r:w:s:a:attempt-2", jobs.workflowStageJobId("r", "w", "s", "a", 2))
        assertEquals("meeting:r:t", jobs.meetingTurnJobId("r", "t"))
    }

    @Test fun delayedCancellationCannotSweepNewTurnInSameRoom() = runBlocking {
        val kernel = NexoJobKernel(InMemoryJobKernelStore())
        val jobs = MeetingJobs { kernel }
        val room = "room"
        val first = jobs.meetingTurnJobId(room, "first")
        val child = jobs.workflowStageJobId(room, "wf", "draft", "author")
        val next = jobs.meetingTurnJobId(room, "next")
        assertTrue(kernel.enqueueJob(first, JobDomain.MEETING_TURN, room))
        assertTrue(kernel.enqueueJob(child, JobDomain.MEETING_WORKFLOW_STAGE, room, parentJobId = first))
        val cancel = jobs.snapshotCancellation(kernel, room)
        assertTrue(kernel.enqueueJob(next, JobDomain.MEETING_TURN, room))
        assertTrue(cancel())
        assertEquals(JobState.CANCELED, kernel.store.get(first)?.state)
        assertEquals(JobState.CANCELED, kernel.store.get(child)?.state)
        assertEquals(JobState.QUEUED, kernel.store.get(next)?.state)
    }
}
