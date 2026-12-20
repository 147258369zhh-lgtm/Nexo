package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.fork.meeting.MeetingTurnOutcome
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskResumptionTest {
    private fun approval() = PendingApprovalItem(
        approvalId = "auto-appr-1", runId = "task", toolName = "sync", origin = PolicyOrigin.AUTOMATION_TASK,
        risk = PolicyRisk.STANDARD_WRITE, status = PendingApprovalStatus.APPROVED_ONCE,
        title = "sync", who = "workflow", what = "write", target = "local", reason = "manual",
        createdAtMs = 100, expiresAtMs = 200, decidedAtMs = 110,
    )

    @Test fun approvalReconciliationChecksOwnershipAndPropagatesCancellation() = runBlocking {
        val item = approval()
        val delivered = mutableListOf<String>()
        suspend fun attempt(owner: String, find: suspend (String) -> PendingApprovalItem?) =
            reconcileTaskApproval(owner, item.approvalId, find, { delivered.add(it.runId) }, { error(it) })
        attempt("task") { null }
        attempt("another") { item }
        assertTrue(delivered.isEmpty())
        attempt("task") { id -> assertEquals(item.approvalId, id); item }
        assertEquals(listOf("task"), delivered)
        val cancelled = CancellationException("cancel")
        assertEquals(cancelled, runCatching { attempt("task") { throw cancelled } }.exceptionOrNull())
    }

    @Test fun approvalRequiresWaitingStateLiveTicketAndUnstartedCursor() {
        val item = approval()
        val cursor = WorkflowCheckpoint(pendingApprovalId = item.approvalId)
        val run = AgentTaskRunEntity(
            "task", "definition", null, 10, 1, "manual:test", AgentTaskState.WAITING_AUTH,
            createdAt = 10, updatedAt = 10, workflowCheckpointJson = cursor.json(),
        )
        assertTrue(run.canResumeApproval(item, 199))
        assertFalse(run.canResumeApproval(item, 200))
        assertFalse(run.copy(state = AgentTaskState.RUNNING).canResumeApproval(item, 199))
        assertFalse(run.copy(workflowCheckpointJson = cursor.copy(stepStarted = true).json()).canResumeApproval(item, 199))
        assertFalse(run.canResumeApproval(item.copy(approvalId = "auto-appr-2"), 199))
    }

    private val request = AgentTaskExecutionRequest(
        "task", "runtime", "def", AgentTaskRunKind.MEETING, "room", "start", "{}",
        AutomationSpec(
            allowedTools = listOf("read", "schedule_*", "automation_*", "deny"),
            disallowedTools = listOf("deny"), quietProgress = true,
        ).json(), 0, 1, continuationInput = "more",
    )

    @Test fun meetingCannotRescheduleOrEscapeTheOriginalToolScope() = runBlocking {
        val result = runScheduledMeeting(request) { room, text, policy, quiet, parent ->
            assertEquals("room", room)
            assertEquals(request.resumePrompt(), text)
            assertTrue(quiet)
            assertEquals("task:task", parent)
            assertTrue(policy.isAllowed("read"))
            for (tool in listOf("schedule_now", "automation_create", "deny", "other")) {
                assertFalse(policy.isAllowed(tool))
            }
            MeetingTurnOutcome.SUCCEEDED
        }
        assertEquals(AgentTaskExecutionResult.Succeeded("meeting:room:runtime"), result)
    }

    @Test fun roomStopSettlesButWorkerCancellationPropagates() = runBlocking {
        val stopped = runScheduledMeeting(request) { _, _, _, _, _ -> throw CancellationException("room stop") }
        assertEquals("MEETING_STOPPED", (stopped as AgentTaskExecutionResult.Failed).code)
        var returnedAfterCancellation = false
        val failure = runCatching {
            coroutineScope {
                runScheduledMeeting(request) { _, _, _, _, _ ->
                    cancel("worker stop")
                    throw CancellationException("worker stop")
                }
                returnedAfterCancellation = true
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertFalse(returnedAfterCancellation)
    }

    @Test fun incompleteMeetingsDoNotPublishSuccess() = runBlocking {
        for (outcome in listOf(MeetingTurnOutcome.REJECTED, MeetingTurnOutcome.HANDLED, MeetingTurnOutcome.PARTIAL)) {
            val failed = runScheduledMeeting(request) { _, _, _, _, _ -> outcome }
            assertEquals("MEETING_RUN_FAILED", (failed as AgentTaskExecutionResult.Failed).code)
        }
    }
}
