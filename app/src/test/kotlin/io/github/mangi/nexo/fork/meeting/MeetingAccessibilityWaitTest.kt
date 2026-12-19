package io.github.mangi.nexo.fork.meeting

import android.content.Context
import io.github.mangi.nexo.agent.accessibility.AccessibilityWaitPhase
import io.github.mangi.nexo.agent.accessibility.textResource
import io.github.mangi.nexo.agent.runtime.AgentEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import android.app.Application
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@Config(sdk = [33], application = Application::class)
@org.robolectric.annotation.SQLiteMode(org.robolectric.annotation.SQLiteMode.Mode.NATIVE)
class MeetingAccessibilityWaitTest {
    private lateinit var context: Context
    @Before fun setup() { context = RuntimeEnvironment.getApplication(); MeetingDatabase.closeForTests(); io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context) }
    @After fun cleanup() { MeetingDatabase.closeForTests(); io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context) }

    private suspend fun room(): String = MeetingRepository.createRoom(context, "Meeting", MeetingParticipantDraft("lead", "Lead", "host"), emptyList()).also {
        MeetingRepository.setRoomStatus(context, it, MeetingRoomStatus.RUNNING)
    }
    private suspend fun record(room: String, phase: AccessibilityWaitPhase) = MeetingRepository.recordAccessibilityWait(context, room, "lead", "Lead", "run", AgentEvent.AccessibilityWaiting(1, phase))

    @Test fun phaseUpdatePreservesMessageLocationAndCannotReplayOldWaitingAfterRestored() = runBlocking(Dispatchers.IO) {
        val room = room()
        record(room, AccessibilityWaitPhase.WAITING)
        val first = MeetingRepository.snapshot(context, room).first()!!.messages.single()
        MeetingRepository.appendMessage(context, room, MeetingAuthorType.USER, null, "You", "followup")
        record(room, AccessibilityWaitPhase.RESTORED)
        record(room, AccessibilityWaitPhase.WAITING)
        val messages = MeetingRepository.snapshot(context, room).first()!!.messages
        assertEquals(2, messages.size)
        assertEquals(first.id, messages.first().id)
        assertEquals(first.sortIndex, messages.first().sortIndex)
        assertTrue(messages.first().content.contains(context.getString(AccessibilityWaitPhase.RESTORED.textResource())))
    }

    @Test fun processRecoveryEndsWaitingAndDoesNotRepeatTheGuiTask() = runBlocking(Dispatchers.IO) {
        val room = room()
        record(room, AccessibilityWaitPhase.WAITING)
        assertEquals(1, MeetingRepository.recoverInterruptedRuns(context))
        val snapshot = MeetingRepository.snapshot(context, room).first()!!
        assertEquals(MeetingRoomStatus.WAITING_FOR_USER, snapshot.room.status)
        assertTrue(snapshot.messages.first().content.contains(context.getString(AccessibilityWaitPhase.CANCELLED.textResource())))
        assertEquals(0, MeetingRepository.recoverInterruptedRuns(context))
    }

    @Test fun delayedEventCannotResurrectDeletedRoomOrStartWaitingInIdleRoom() = runBlocking(Dispatchers.IO) {
        val room = room()
        MeetingRepository.setRoomStatus(context, room, MeetingRoomStatus.WAITING_FOR_USER)
        record(room, AccessibilityWaitPhase.WAITING)
        assertTrue(MeetingRepository.snapshot(context, room).first()!!.messages.isEmpty())
        MeetingRepository.deleteRoom(context, room)
        record(room, AccessibilityWaitPhase.RESTORED)
        assertNull(MeetingRepository.snapshot(context, room).first())
    }

    @Test fun visibleTimelineReceivesOnlyTheNewestTypedPhaseForEachCard() = runBlocking(Dispatchers.IO) {
        val room = room()
        record(room, AccessibilityWaitPhase.WAITING)
        record(room, AccessibilityWaitPhase.RESTORED)
        MeetingRepository.appendEvent(context, room, null, "unrelated_event", org.json.JSONObject().put("secret", "not for display"))
        val snapshot = MeetingRepository.snapshot(context, room).first()!!
        assertEquals(1, snapshot.timelineEvents.size)
        assertEquals("restored", org.json.JSONObject(snapshot.timelineEvents.single().payloadJson).getString("phase"))
        assertEquals(snapshot.timelineEvents, snapshot.toUiState().timelineEvents)
        assertEquals(2, MeetingDatabase.get(context).meetingDao().accessibilityWaitEvents(room).size)
    }

    @Test fun participantWaitingBelongsToCurrentTask() = runBlocking(Dispatchers.IO) {
        val room = room()
        MeetingRepository.appendMessage(context, room, MeetingAuthorType.USER, null, "You", "work", now = 100)
        val snapshot = MeetingRepository.snapshot(context, room).first()!!
        val worker = MeetingParticipantEntity(roomId = room, profileName = "worker", displayName = "Worker", profileSummary = "")
        val task = MeetingTaskEntity(id = "current", roomId = room, participantProfile = "worker", instruction = "work",
            status = MeetingTaskStatus.RUNNING, createdAt = 101, updatedAt = 101)
        fun event(taskId: String?, type: String) = MeetingEventEntity(id = 1, roomId = room, taskId = taskId,
            type = type, payloadJson = "{\"profile\":\"worker\",\"phase\":\"waiting\"}", createdAt = 102)
        fun state(events: List<MeetingEventEntity>) = snapshot.copy(participants = snapshot.participants + worker,
            tasks = listOf(task), timelineEvents = events).toUiState()

        assertFalse(state(listOf(event("old", "accessibility_wait:old"))).isParticipantWaiting("worker"))
        assertFalse(state(listOf(event(null, "accessibility_wait:legacy"))).isParticipantWaiting("worker"))
        assertTrue(state(listOf(event("current", "accessibility_wait:current"))).isParticipantWaiting("worker"))
        assertTrue(state(listOf(event("current", "approval_wait:current" ).copy(payloadJson =
            "{\"profile\":\"worker\",\"phase\":\"REQUESTED\"}"))).isParticipantWaiting("worker"))
    }

    @Test fun accessibilityWaitPersistsTaskAssociation() = runBlocking(Dispatchers.IO) {
        val room = room()
        MeetingRepository.recordAccessibilityWait(context, room, "worker", "Worker", "run",
            AgentEvent.AccessibilityWaiting(1, AccessibilityWaitPhase.WAITING), "task")
        val snapshot = MeetingRepository.snapshot(context, room).first()!!
        assertEquals("task", snapshot.timelineEvents.single().taskId)
        assertEquals("task", snapshot.messages.single().taskId)
        MeetingRepository.recordAccessibilityWait(context, room, "worker", "Worker", "run",
            AgentEvent.AccessibilityWaiting(1, AccessibilityWaitPhase.RESTORED))
        assertEquals("task", MeetingRepository.snapshot(context, room).first()!!.messages.single().taskId)
    }

    @Test fun hostWaitingAcceptsCurrentTaskAndIndependentCoordination() = runBlocking(Dispatchers.IO) {
        val room = room()
        MeetingRepository.appendMessage(context, room, MeetingAuthorType.USER, null, "You", "work", now = 100)
        val snapshot = MeetingRepository.snapshot(context, room).first()!!
        val task = MeetingTaskEntity(id = "current", roomId = room, participantProfile = "lead", instruction = "work",
            status = MeetingTaskStatus.RUNNING, createdAt = 101, updatedAt = 101)
        fun event(taskId: String?) = MeetingEventEntity(id = 1, roomId = room, taskId = taskId,
            type = "accessibility_wait:run", payloadJson = "{\"profile\":\"lead\",\"phase\":\"waiting\"}", createdAt = 102)
        fun state(tasks: List<MeetingTaskEntity>, taskId: String?) = snapshot.copy(tasks = tasks,
            timelineEvents = listOf(event(taskId))).toUiState()

        assertFalse(state(listOf(task), "old").isParticipantWaiting("lead"))
        assertTrue(state(listOf(task), null).isParticipantWaiting("lead"))
        assertTrue(state(listOf(task), "current").isParticipantWaiting("lead"))
        assertTrue(state(emptyList(), null).isParticipantWaiting("lead"))
    }

    @Test fun sameRunIdInAnotherRoomCannotRewriteAWaitingCard() = runBlocking(Dispatchers.IO) {
        val owner = room()
        val other = room()
        record(owner, AccessibilityWaitPhase.WAITING)
        val dao = MeetingDatabase.get(context).meetingDao()
        val original = dao.messages(owner).single()
        record(other, AccessibilityWaitPhase.RESTORED)
        assertEquals(original, dao.messages(owner).single())
        assertTrue(dao.accessibilityWaitEvents(other).isEmpty())
        assertTrue(dao.messages(other).isEmpty())
    }

    @Test fun duplicateMessageIdCannotMoveAUserMessageIntoAnotherRoom() = runBlocking(Dispatchers.IO) {
        val owner = room()
        val other = room()
        val message = MeetingRepository.appendMessage(context, owner, MeetingAuthorType.USER, null, "You", "original")
        val failure = runCatching {
            MeetingRepository.appendMessage(context, other, MeetingAuthorType.AGENT, "lead", "Lead",
                "other result", messageId = message.id)
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        val dao = MeetingDatabase.get(context).meetingDao()
        assertEquals(message, dao.message(message.id))
        assertTrue(dao.messages(other).isEmpty())
    }

    @Test fun rejectedJournalEntryRollsBackTaskCreationAndRoomStatus() = runBlocking(Dispatchers.IO) {
        val room = room()
        val db = MeetingDatabase.get(context)
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER reject_journal BEFORE INSERT ON meeting_events " +
            "WHEN NEW.type IN ('task_queued', 'room_failed') BEGIN SELECT RAISE(ABORT, 'rejected'); END")
        assertTrue(runCatching { MeetingRepository.createTask(context, room, "lead", "work") }.isFailure)
        assertTrue(db.meetingDao().tasks(room).isEmpty())
        assertTrue(runCatching { MeetingRepository.setRoomStatus(context, room, MeetingRoomStatus.FAILED) }.isFailure)
        assertEquals(MeetingRoomStatus.RUNNING, db.meetingDao().room(room)!!.status)
    }

    @Test fun recoveryFailureDoesNotCommitAPartialTranscriptOrRepeatRecovery() = runBlocking(Dispatchers.IO) {
        val room = room()
        val db = MeetingDatabase.get(context)
        val dao = db.meetingDao()
        val task = MeetingRepository.createTask(context, room, "lead", "work")
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER reject_recovery BEFORE INSERT ON meeting_events " +
            "WHEN NEW.type = 'interrupted_run_recovered' BEGIN SELECT RAISE(ABORT, 'rejected'); END")
        assertTrue(runCatching { MeetingRepository.recoverInterruptedRuns(context) }.isFailure)
        assertEquals(MeetingTaskStatus.QUEUED, dao.taskInRoom(room, task.id)!!.status)
        assertTrue(dao.messages(room).isEmpty())
        sql.execSQL("DROP TRIGGER reject_recovery")
        assertEquals(1, MeetingRepository.recoverInterruptedRuns(context))
        assertEquals(0, MeetingRepository.recoverInterruptedRuns(context))
        assertEquals(1, dao.messages(room).size)
        assertEquals(MeetingTaskStatus.FAILED, dao.taskInRoom(room, task.id)!!.status)
    }

    @Test fun terminalResultIsNotErasedByLateCancellation() = runBlocking(Dispatchers.IO) {
        val room = room()
        val dao = MeetingDatabase.get(context).meetingDao()
        val task = MeetingRepository.createTask(context, room, "lead", "work")
        val result = MeetingRepository.appendMessage(context, room, MeetingAuthorType.HOST, "lead", "Lead", "done", taskId = task.id)
        MeetingRepository.updateTask(context, task, MeetingTaskStatus.COMPLETED, resultMessageId = result.id)
        MeetingRepository.updateTask(context, task, MeetingTaskStatus.CANCELLED)
        val saved = checkNotNull(dao.taskInRoom(room, task.id))
        assertEquals(MeetingTaskStatus.COMPLETED, saved.status)
        assertEquals(result.id, saved.resultMessageId)
        assertNull(dao.latestEvent(room, "task_cancelled"))
    }

    @Test fun taskUpdatesCannotMoveAnExistingTaskToAnotherRoom() = runBlocking(Dispatchers.IO) {
        val owner = room()
        val other = room()
        val task = MeetingRepository.createTask(context, owner, "lead", "work")
        val failure = runCatching {
            MeetingRepository.updateTask(context, task.copy(roomId = other), MeetingTaskStatus.RUNNING)
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        val dao = MeetingDatabase.get(context).meetingDao()
        assertEquals(task, dao.taskInRoom(owner, task.id))
        assertNull(dao.latestEvent(other, "task_running"))
    }

    @Test fun ignoredPrivacyMarkerRollsBackTheMessage() = runBlocking(Dispatchers.IO) {
        val room = room()
        val db = MeetingDatabase.get(context)
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER ignore_origin BEFORE INSERT ON meeting_events " +
            "WHEN NEW.type GLOB 'notebook_origin:*' BEGIN SELECT RAISE(IGNORE); END")
        val failure = runCatching {
            MeetingRepository.appendMessage(context, room, MeetingAuthorType.USER, null, "You", "private", onDeviceOnly = true)
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertTrue(db.meetingDao().messages(room).isEmpty())
    }

    @Test fun invalidCheckpointRollsBackOnlyItsOwnRoom() = runBlocking(Dispatchers.IO) {
        val bad = room()
        val good = room()
        val dao = MeetingDatabase.get(context).meetingDao()
        dao.insertEvent(MeetingEventEntity(roomId = bad, type = "workflow_checkpoint:damaged",
            payloadJson = "{", createdAt = 1))
        val failure = runCatching { MeetingRepository.recoverInterruptedRuns(context) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(MeetingRoomStatus.RUNNING, dao.room(bad)!!.status)
        assertTrue(dao.messages(bad).isEmpty())
        assertEquals(MeetingRoomStatus.WAITING_FOR_USER, dao.room(good)!!.status)
        assertEquals(1, dao.messages(good).size)
        assertTrue(runCatching { MeetingRepository.recoverInterruptedRuns(context) }.isFailure)
        assertEquals(1, dao.messages(good).size)
    }
}
