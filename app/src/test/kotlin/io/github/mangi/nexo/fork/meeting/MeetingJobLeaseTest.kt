package io.github.mangi.nexo.fork.meeting

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.agent.runtime.RunInputRequest
import io.github.mangi.nexo.fork.jobs.NexoJobKernel
import io.github.zhh_lgtm.nexo.kernel.api.InMemoryJobKernelStore
import io.github.zhh_lgtm.nexo.kernel.api.JobDomain
import io.github.zhh_lgtm.nexo.kernel.api.JobState
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.UserInputPart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MeetingJobLeaseTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val kernel = NexoJobKernel(InMemoryJobKernelStore())
    private val jobs = MeetingJobs { kernel }

    @Before fun setup() {
        MeetingDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(app)
    }

    @After fun cleanup() {
        MeetingDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(app)
    }

    private suspend fun room() = MeetingRepository.createRoom(app, "room",
        MeetingParticipantDraft("lead", "Lead", "host"), emptyList())

    @Test fun rejectedTurnCannotReacquireOrSettleSomebodyElsesLease() = runBlocking(Dispatchers.IO) {
        val job = jobs.meetingTurnJobId("room", "same")
        assertTrue(kernel.enqueueJob(job, JobDomain.MEETING_TURN, "room"))
        assertTrue(kernel.startLeasedJob(job))
        var executed = false
        val failure = runCatching {
            jobs.withMeetingTurnJob(app, "room", "same") { executed = true }
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertFalse(executed)
        assertEquals(JobState.RUNNING, kernel.store.get(job)?.state)
        assertNotNull(kernel.store.getLease(job))
    }

    @Test fun exhaustedStageAttemptsNeverExecuteWithoutLeasing() = runBlocking(Dispatchers.IO) {
        val actor = "member\\\""
        repeat(16) { index ->
            val id = jobs.workflowStageJobId("room", "wf", "draft", actor, index + 1)
            assertTrue(kernel.enqueueJob(id, JobDomain.MEETING_WORKFLOW_STAGE, "room"))
            assertTrue(kernel.startLeasedJob(id))
            assertTrue(kernel.markFailed(id, "ERROR", "failed"))
        }
        var executed = false
        val failure = runCatching {
            jobs.withWorkflowStageJob(app, "room", "wf", "draft", actor) { executed = true }
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertFalse(executed)
    }

    @Test fun rejectedTurnIsRecordedAsFailureAndEscapedMetadataSurvives() = runBlocking(Dispatchers.IO) {
        val room = "room\\\""
        assertFalse(jobs.withMeetingTurnJob(app, room, "a") { false })
        val job = checkNotNull(kernel.store.get(jobs.meetingTurnJobId(room, "a")))
        assertEquals(JobState.FAILED, job.state)
        assertEquals(room, JSONObject(job.metadataJson).getString("roomId"))
        assertNull(kernel.store.getLease(job.id))
    }

    @Test fun foregroundDenialLeavesAnswerUnconsumed() = runBlocking(Dispatchers.IO) {
        val room = room()
        val runs = object : MeetingRuns(
            MeetingRepository, jobs, acquire = { _, _, _ -> false }, release = { error("release") },
            inputStore = { error("outbox touched") }, resume = { _, _, _ -> error("resumed") },
            execute = { _, _, _ -> error("executed") },
        ) {}
        val input = RunInputRequest("run", RunSource.MEETING_HOST,
            UserInputPart("part", "request", "question", emptyList(), true), targetId = room, recovered = true)
        assertFalse(runs.resumeInput(app, input, "answer"))
        assertFalse(runs.isRunning(room))
        assertTrue(MeetingDatabase.get(app).meetingDao().messages(room).isEmpty())
    }

    @Test fun rejectedResumeSettlementPreservesOriginalTaskAndDoesNotPublishReply() = runBlocking(Dispatchers.IO) {
        val room = room()
        val db = MeetingDatabase.get(app)
        val dao = db.meetingDao()
        val participant = dao.participants(room).single()
        val task = MeetingRepository.startResumeTask(app, participant)
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_receipt BEFORE INSERT ON meeting_events " +
            "WHEN NEW.type = 'task_completed' BEGIN SELECT RAISE(IGNORE); END")
        val failure = runCatching {
            MeetingRepository.commitParticipantReply(app, participant, "text", null, false, task, resumed = true)
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertTrue(dao.messages(room).isEmpty())
        assertEquals(MeetingTaskStatus.RUNNING, dao.taskInRoom(room, task.id)!!.status)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_receipt")
        val reply = MeetingRepository.commitParticipantReply(app, participant, "text", null, false, task, resumed = true)
        MeetingRepository.failResumeTask(app, task)
        assertEquals(reply.id, dao.taskInRoom(room, task.id)!!.resultMessageId)
        assertEquals(MeetingRoomStatus.WAITING_FOR_USER, dao.room(room)!!.status)
        assertEquals(2, dao.messages(room).size)
    }

    @Test fun blockedPendingDeletionCannotStartAnUncommittedTurn() = runBlocking(Dispatchers.IO) {
        val room = room()
        val db = MeetingDatabase.get(app)
        val dao = db.meetingDao()
        val original = dao.room(room)
        val turn = MeetingRepository.persistPendingTurn(app, room,
            QueuedMeetingTurn("input", io.github.mangi.nexo.data.repository.ConversationAttachments()))
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER ignore_deletion BEFORE DELETE ON meeting_events " +
            "WHEN OLD.type GLOB 'pending_turn:*' BEGIN SELECT RAISE(IGNORE); END")
        val failure = runCatching {
            MeetingRepository.beginTurn(app, room, turn.id, turn.text, turn.attachments, false,
                MeetingRoutingDecision.HostDispatch(turn.text))
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(original, dao.room(room))
        assertTrue(dao.messages(room).isEmpty())
        assertEquals("pending_turn:${turn.id}", dao.pendingTurnEvents().single().type)
    }

    @Test fun pendingIdConflictIsNotForgottenAndDoesNotBlockAnotherMessage() = runBlocking(Dispatchers.IO) {
        val room = room()
        val dao = MeetingDatabase.get(app).meetingDao()
        val empty = io.github.mangi.nexo.data.repository.ConversationAttachments()
        val conflict = MeetingRepository.persistPendingTurn(app, room, QueuedMeetingTurn("pending", empty))
        val good = MeetingRepository.persistPendingTurn(app, room, QueuedMeetingTurn("valid", empty))
        dao.insertMessage(MeetingMessageEntity(
            id = conflict.id, roomId = room, sortIndex = 0, authorType = MeetingAuthorType.USER,
            authorProfile = null, authorName = "You", content = "unrelated", createdAt = 1,
        ))
        assertTrue(runCatching { MeetingRepository.recoverInterruptedRuns(app, kernel) }.isFailure)
        assertEquals("pending_turn:${conflict.id}", dao.pendingTurnEvents().single().type)
        assertEquals("unrelated", dao.message(conflict.id)!!.content)
        assertEquals("valid", dao.message(good.id)!!.content)
    }

    @Test fun activeStageCollisionCannotDispatchParallelDuplicateWork() = runBlocking(Dispatchers.IO) {
        val id = jobs.workflowStageJobId("room", "wf", "draft", "member")
        assertTrue(kernel.enqueueJob(id, JobDomain.MEETING_WORKFLOW_STAGE, "room"))
        assertTrue(kernel.startLeasedJob(id))
        var ran = false
        val failure = runCatching {
            jobs.withWorkflowStageJob(app, "room", "wf", "draft", "member") { ran = true }
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertFalse(ran)
        assertEquals(JobState.RUNNING, kernel.store.get(id)?.state)
        assertNull(kernel.store.get("$id:attempt-2"))
    }
}
