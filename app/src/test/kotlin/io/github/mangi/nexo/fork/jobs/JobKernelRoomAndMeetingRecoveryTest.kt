package io.github.mangi.nexo.fork.jobs

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import io.github.mangi.nexo.fork.meeting.MeetingJobBridge
import io.github.mangi.nexo.fork.meeting.MeetingParticipantDraft
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.fork.meeting.MeetingRoomStatus
import io.github.mangi.nexo.fork.tasks.AgentScheduleKind
import io.github.mangi.nexo.fork.tasks.AgentScheduleRule
import io.github.mangi.nexo.fork.tasks.AgentTaskCoordinator
import io.github.mangi.nexo.fork.tasks.AgentTaskDraft
import io.github.mangi.nexo.fork.tasks.AgentTaskExecutionResult
import io.github.mangi.nexo.fork.tasks.AgentTaskRepository
import io.github.mangi.nexo.fork.tasks.AgentTaskRunKind
import io.github.mangi.nexo.fork.tasks.AgentTaskRunner
import io.github.mangi.nexo.fork.tasks.MissedRunPolicy
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoAutomationDatabase
import io.github.zhh_lgtm.nexo.kernel.api.JobDomain
import io.github.zhh_lgtm.nexo.kernel.api.JobRecord
import io.github.zhh_lgtm.nexo.kernel.api.JobState
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class JobKernelRoomAndMeetingRecoveryTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
        NexoJobKernel.clearLiveHandlesForTests()
    }

    @After
    fun tearDown() {
        NexoJobKernel.clearLiveHandlesForTests()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun migratesAutomationDbV1ToV2AndValidatesJobKernel() = runBlocking {
        val migrationDbName = "mig_v1_v2.db"
        context.deleteDatabase(migrationDbName)
        val dbFile = context.getDatabasePath(migrationDbName)
        dbFile.parentFile?.mkdirs()

        // Create authentic v1 schema from Room's exported 1.json.
        val schemaFile = locateAutomationV1Schema()
        val schemaRoot = JSONObject(schemaFile.readText()).getJSONObject("database")
        val entities = schemaRoot.getJSONArray("entities")
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sqlite ->
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val tableName = entity.getString("tableName")
                val createSql = entity.getString("createSql").replace("\${TABLE_NAME}", tableName)
                sqlite.execSQL(createSql)
                val indices = entity.optJSONArray("indices")
                if (indices != null) {
                    for (j in 0 until indices.length()) {
                        val idxSql = indices.getJSONObject(j).getString("createSql")
                            .replace("\${TABLE_NAME}", tableName)
                        sqlite.execSQL(idxSql)
                    }
                }
            }
            sqlite.execSQL(
                "INSERT INTO meeting_rooms(id, title, host_profile, status, created_at, updated_at) " +
                    "VALUES('room-v1', 'Legacy Room', 'meeting-host', 'idle', 100, 100)",
            )
            sqlite.version = 1
        }

        val migrated = Room.databaseBuilder(context, NexoAutomationDatabase::class.java, migrationDbName)
            .addMigrations(NexoAutomationDatabase.MIGRATION_1_2, NexoAutomationDatabase.MIGRATION_2_3, NexoAutomationDatabase.MIGRATION_3_4)
            .allowMainThreadQueries()
            .build()
        try {
            assertEquals("Legacy Room", migrated.meetingDao().room("room-v1")?.title)
            assertEquals(DatabaseRegistry.AUTOMATION_DB_VERSION, migrated.openHelper.writableDatabase.version)

            val store = RoomJobKernelStore(migrated.jobKernelDao())
            assertTrue(
                store.enqueue(
                    JobRecord(
                        id = "task:mig-1",
                        domain = JobDomain.SCHEDULED_TASK,
                        subjectId = "def-1",
                        createdAtMs = 500L,
                    ),
                ),
            )
            assertEquals(JobState.QUEUED, store.get("task:mig-1")?.state)
        } finally {
            migrated.close()
            context.deleteDatabase(migrationDbName)
        }
    }

    @Test
    fun roomJobKernelFencesCasTransitionsRenewsLeasesAndRecoversStaleMeetingAndTaskJobs() = runBlocking(Dispatchers.IO) {
        val db = NexoAutomationDatabase.get(context)
        var now = 10_000L
        val kernel = NexoJobKernel(
            store = RoomJobKernelStore(db.jobKernelDao()),
            ownerId = "owner-a",
            clock = { now },
        )

        val roomId = MeetingRepository.createRoom(
            context = context,
            title = "Crash Recovery Room",
            host = MeetingParticipantDraft("meeting-host", "Host", "Coordinates", isHost = true),
            participants = listOf(MeetingParticipantDraft("coder", "Coder", "Implements")),
            now = now,
        )
        MeetingRepository.setRoomStatus(context, roomId, MeetingRoomStatus.RUNNING, now)

        val meetingJobId = MeetingJobBridge.meetingTurnJobId(roomId, "turn-crash-1")
        assertTrue(kernel.enqueueJob(meetingJobId, JobDomain.MEETING_TURN, roomId, idempotencyKey = meetingJobId))
        assertTrue(kernel.startLeasedJob(meetingJobId, leaseDurationMs = 5_000L))

        val taskJobId = "task:run-crash-1"
        assertTrue(kernel.enqueueJob(taskJobId, JobDomain.SCHEDULED_TASK, "def-crash", idempotencyKey = taskJobId))
        assertTrue(kernel.startLeasedJob(taskJobId, leaseDurationMs = 5_000L))

        // The same process cannot dispatch an active job twice or clear another owner's fence.
        assertFalse(kernel.startLeasedJob(taskJobId))
        assertFalse(NexoJobKernel(kernel.store, "owner-b").markSucceeded(taskJobId))
        assertNull(kernel.store.acquireLease(meetingJobId, "owner-b", now + 5_000L, 5_000L))

        // Competing owner cannot steal or CAS-transition a leased job.
        assertNull(kernel.store.acquireLease(taskJobId, "owner-b", now + 1_000L, 5_000L))
        assertFalse(
            kernel.store.transitionState(
                jobId = taskJobId,
                expectedState = JobState.RUNNING,
                nextState = JobState.SUCCEEDED,
                ownerId = "owner-b",
                nowMs = now + 1_000L,
            ),
        )

        // Renew task job lease, but let meeting job expire to simulate process death.
        now = 13_000L
        assertTrue(kernel.store.renewLease(taskJobId, "owner-a", now, 10_000L))

        now = 16_000L // meetingJob expired at 15_000L; taskJob valid until 23_000L.
        assertFalse(kernel.markSucceeded(meetingJobId))
        assertFalse(kernel.markWaiting(meetingJobId))
        val recoveredRooms = MeetingRepository.recoverInterruptedRuns(context, jobKernel = kernel)
        assertEquals(1, recoveredRooms)
        assertEquals(JobState.INTERRUPTED, kernel.store.get(meetingJobId)?.state)
        assertNull(kernel.store.getLease(meetingJobId))
        assertEquals(MeetingRoomStatus.WAITING_FOR_USER, db.meetingDao().room(roomId)?.status)
        // Live task job was NOT interrupted before expiry.
        assertEquals(JobState.RUNNING, kernel.store.get(taskJobId)?.state)

        // Advance past taskJob expiry and verify task recovery.
        now = 25_000L
        val taskRecovery = kernel.recoverStaleLeases(JobDomain.SCHEDULED_TASK)
        assertEquals(listOf(taskJobId), taskRecovery.recoveredJobIds)
        assertEquals(JobState.INTERRUPTED, kernel.store.get(taskJobId)?.state)
    }

    @Test
    fun cascadingCancelPropagatesFromScheduledTaskToMeetingAndSpecialistJobs() = runBlocking(Dispatchers.IO) {
        val db = NexoAutomationDatabase.get(context)
        val dao = db.agentTaskDao()
        val now = 100_000L
        val ids = AgentTaskRepository(dao, clock = { now }).create(
            AgentTaskDraft(
                title = "Parent Scheduled Task",
                runKind = AgentTaskRunKind.MEETING,
                targetId = "room-cascade",
                promptTemplate = "Run review meeting",
                schedule = AgentScheduleRule(AgentScheduleKind.INTERVAL, now, intervalMinutes = 60),
                missedRunPolicy = MissedRunPolicy.RUN_ONCE,
            ),
        )
        val runId = requireNotNull(AgentTaskRepository(dao, clock = { now }).runNow(ids.definitionId))
        val taskJobId = AgentTaskCoordinator.taskJobId(runId)
        val meetingJobId = MeetingJobBridge.meetingTurnJobId("room-cascade", "turn-1")
        val specialistJobId = MeetingJobBridge.workflowStageJobId("room-cascade", "wf-1", "analyze", "coder")

        val specialistLiveJob = Job()
        val specialistHookInvoked = AtomicBoolean(false)
        val kernel = NexoJobKernel(
            store = RoomJobKernelStore(db.jobKernelDao()),
            ownerId = "owner-cascade",
            clock = { now },
        )
        assertTrue(kernel.enqueueJob(taskJobId, JobDomain.SCHEDULED_TASK, ids.definitionId))
        assertTrue(kernel.startLeasedJob(taskJobId))
        assertTrue(kernel.enqueueJob(meetingJobId, JobDomain.MEETING_TURN, "room-cascade", parentJobId = taskJobId))
        assertTrue(kernel.startLeasedJob(meetingJobId))
        assertTrue(kernel.enqueueJob(specialistJobId, JobDomain.SUBAGENT_TASK, "meeting:room-cascade", parentJobId = meetingJobId))
        assertTrue(
            kernel.startLeasedJob(
                specialistJobId,
                handle = JobCancellationHandle(
                    coroutineJob = specialistLiveJob,
                    onCancel = { specialistHookInvoked.set(true) },
                ),
            ),
        )

        val coordinator = AgentTaskCoordinator(
            dao = dao,
            runner = AgentTaskRunner { AgentTaskExecutionResult.Succeeded("noop") },
            clock = { now + 50L },
            jobKernel = kernel,
        )
        assertTrue(coordinator.cancelRun(runId))

        assertEquals(JobState.CANCELED, kernel.store.get(taskJobId)?.state)
        assertEquals(JobState.CANCELED, kernel.store.get(meetingJobId)?.state)
        assertEquals(JobState.CANCELED, kernel.store.get(specialistJobId)?.state)
        assertTrue(specialistLiveJob.isCancelled)
        assertTrue(specialistHookInvoked.get())
    }

    @Test
    fun foreignOwnerActiveLeaseIsReclaimedImmediatelyOnProcessRecovery() = runBlocking(Dispatchers.IO) {
        val db = NexoAutomationDatabase.get(context)
        val now = 50_000L
        val previousProcessKernel = NexoJobKernel(
            store = RoomJobKernelStore(db.jobKernelDao()),
            ownerId = "dead-process-owner",
            clock = { now },
        )
        val jobId = "meeting:foreign-lease-1"
        assertTrue(previousProcessKernel.enqueueJob(jobId, JobDomain.MEETING_TURN, "room-foreign"))
        // Lease does not expire for 10 full minutes.
        assertTrue(previousProcessKernel.startLeasedJob(jobId, leaseDurationMs = 600_000L))

        val restartedProcessKernel = NexoJobKernel(
            store = RoomJobKernelStore(db.jobKernelDao()),
            ownerId = "new-process-owner",
            clock = { now + 5_000L },
        )
        val report = restartedProcessKernel.recoverStaleLeases(JobDomain.MEETING_TURN)
        assertEquals(listOf(jobId), report.recoveredJobIds)
        assertEquals(JobState.INTERRUPTED, restartedProcessKernel.store.get(jobId)?.state)
        assertNull(restartedProcessKernel.store.getLease(jobId))
    }

    @Test
    fun workflowStageRetryUsesDistinctAttemptJobIdAndCancelTreeCancelsAttachedRuntimeAndRemoteRuns() = runBlocking(Dispatchers.IO) {
        val db = NexoAutomationDatabase.get(context)
        val now = 200_000L
        val cancelledRuntimeIds = mutableListOf<String>()
        val cancelledRemoteBindings = mutableListOf<Pair<String, String>>()
        val kernel = NexoJobKernel(
            store = RoomJobKernelStore(db.jobKernelDao()),
            ownerId = "owner-meeting-cancel",
            clock = { now },
            runtimeCanceller = { cancelledRuntimeIds += it },
            remoteCanceller = { agentId, taskId -> cancelledRemoteBindings += agentId to taskId },
        )

        // Retry of the same stage must allocate a distinct :attempt-2 job instead of colliding with attempt 1.
        val store = RoomJobKernelStore(db.jobKernelDao())
        val firstError = runCatching {
            MeetingJobBridge.withWorkflowStageJob(
                context = context,
                roomId = "room-retry",
                workflowRunId = "wf-retry",
                stageId = "draft",
                actorProfile = "coder",
            ) {
                throw IllegalStateException("first attempt failed")
            }
        }.exceptionOrNull()
        assertNotNull(firstError)
        val attempt1Id = MeetingJobBridge.workflowStageJobId("room-retry", "wf-retry", "draft", "coder", attempt = 1)
        val attempt2Id = MeetingJobBridge.workflowStageJobId("room-retry", "wf-retry", "draft", "coder", attempt = 2)
        assertNotEquals(attempt1Id, attempt2Id)
        assertEquals(JobState.FAILED, store.get(attempt1Id)?.state)

        val secondResult = MeetingJobBridge.withWorkflowStageJob(
            context = context,
            roomId = "room-retry",
            workflowRunId = "wf-retry",
            stageId = "draft",
            actorProfile = "coder",
        ) {
            "attempt-2-succeeded"
        }
        assertEquals("attempt-2-succeeded", secondResult)
        assertEquals(JobState.SUCCEEDED, store.get(attempt2Id)?.state)

        // Attached runtime run IDs and remote A2A bindings are cancelled when cancelTree executes.
        val turnJobId = MeetingJobBridge.meetingTurnJobId("room-live-cancel", "turn-1")
        assertTrue(kernel.enqueueJob(turnJobId, JobDomain.MEETING_TURN, "room-live-cancel"))
        assertTrue(kernel.startLeasedJob(turnJobId, handle = JobCancellationHandle()))
        kernel.attachRuntimeRunId(turnJobId, "runtime-participant-run-1")
        kernel.attachRemoteBinding(turnJobId, "remote-agent-1", "remote-task-1")
        // Even if sync cancellation fires first, cancelTree must still cancel attached backend runs.
        NexoJobKernel.cancelLiveHandleSync(turnJobId)
        val cancelledTree = kernel.cancelTree(turnJobId, "user_stopped_meeting")
        assertEquals(listOf(turnJobId), cancelledTree.canceledJobIds)
        assertTrue("runtime-participant-run-1" in cancelledRuntimeIds)
        assertTrue(("remote-agent-1" to "remote-task-1") in cancelledRemoteBindings)
    }

    private fun locateAutomationV1Schema(): File {
        val candidates = listOf(
            File("../data-database/schemas/io.github.mangi.nexo.storage.NexoAutomationDatabase/1.json"),
            File("data-database/schemas/io.github.mangi.nexo.storage.NexoAutomationDatabase/1.json"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate NexoAutomationDatabase/1.json schema from ${File("").absolutePath}")
    }
}
