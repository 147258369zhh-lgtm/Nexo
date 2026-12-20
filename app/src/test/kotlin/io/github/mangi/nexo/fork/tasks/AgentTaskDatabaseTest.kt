package io.github.mangi.nexo.fork.tasks

import android.content.Context
import io.github.mangi.nexo.fork.jobs.NexoJobKernel
import io.github.zhh_lgtm.nexo.kernel.api.InMemoryJobKernelStore
import io.github.zhh_lgtm.nexo.kernel.api.JobState
import androidx.room.Room
import io.github.mangi.nexo.agent.runtime.AgentRuntimeResultStore
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class AgentTaskDatabaseTest {
    private lateinit var database: AgentTaskDatabase
    private lateinit var dao: AgentTaskDao

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication() as Context
        database = Room.inMemoryDatabaseBuilder(context, AgentTaskDatabase::class.java).build()
        dao = database.agentTaskDao()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun claimedRunCompletesOnlyWhileLeaseIsStillOwned() = runBlocking {
        insertTask("task", now = 1_000)

        val claim = requireNotNull(dao.claimNextQueued("worker", 1_000, 2_000))
        assertTrue(dao.markRunning(claim.runId, "worker", "runtime-1", 1_100, 2_100))
        val terminal = AgentTaskState.entries.filter { it.terminal }
        assertTrue(claim.runId in dao.pendingReceiptOwners(terminal))
        assertTrue(dao.complete(claim.runId, "worker", "runtime:42", 1_200))
        assertFalse(claim.runId in dao.pendingReceiptOwners(terminal))

        val run = requireNotNull(dao.run(claim.runId))
        assertEquals(AgentTaskState.SUCCEEDED, run.state)
        assertEquals("runtime:42", run.resultRef)
        assertNull(dao.lease(claim.runId))
        assertEquals(listOf("CLAIMED", "STARTED", "SUCCEEDED"), dao.events(claim.runId).map { it.eventType })
    }

    @Test
    fun lateCompletionCannotOverwriteCancellation() = runBlocking {
        insertTask("task", now = 1_000)

        val claim = requireNotNull(dao.claimNextQueued("worker", 1_000, 60_000))
        assertTrue(dao.markRunning(claim.runId, "worker", "runtime-2", 1_100, 60_000))
        assertTrue(dao.cancel(claim.runId, 1_200))
        assertFalse(dao.complete(claim.runId, "worker", "late-result", 1_300))

        val run = requireNotNull(dao.run(claim.runId))
        assertEquals(AgentTaskState.CANCELED, run.state)
        assertNull(run.resultRef)
    }

    @Test
    fun expiredLeasedRunIsSafeToRequeueButExpiredRunningRunFailsWithoutRetry() = runBlocking {
        insertTask("leased", now = 1_000, scheduledFor = 1_000)
        val leased = requireNotNull(dao.claimNextQueued("worker", 1_000, 2_000))
        val leasedRecovery = dao.recoverExpiredLeases(2_001)

        assertEquals(1, leasedRecovery.requeuedLeasedRuns)
        assertEquals(AgentTaskState.QUEUED, requireNotNull(dao.run(leased.runId)).state)
        assertTrue(dao.cancel(leased.runId, 2_100))

        insertTask("running", now = 3_000, scheduledFor = 3_000)
        val running = requireNotNull(dao.claimNextQueued("worker", 3_000, 4_000))
        assertTrue(dao.markRunning(running.runId, "worker", "runtime-3", 3_100, 4_000))
        val runningRecovery = dao.recoverExpiredLeases(4_001)

        assertEquals(1, runningRecovery.failedRunningRuns)
        val failed = requireNotNull(dao.run(running.runId))
        assertEquals(AgentTaskState.FAILED, failed.state)
        assertEquals("LEASE_EXPIRED", failed.errorCode)
        assertTrue(dao.events(running.runId).any { it.eventType == "LEASE_EXPIRED_FAILED" })
    }

    @Test
    fun expiredWorkflowResumesAtCursorButUnconfirmedStepFailsClosed() = runBlocking {
        insertTask("workflow-resume", now = 1_000, scheduledFor = 1_000)
        val resumable = requireNotNull(dao.claimNextQueued("worker", 1_000, 2_000))
        assertTrue(dao.markRunning(resumable.runId, "worker", "runtime-w1", 1_000, 2_000))
        assertTrue(
            dao.saveWorkflowCheckpoint(
                resumable.runId,
                "worker",
                WorkflowCheckpoint(nextStepIndex = 1, workflowStartedAt = 1_000),
                1_100,
            ),
        )
        val resumed = dao.recoverExpiredLeases(2_001)
        assertEquals(1, resumed.resumedWorkflowRuns)
        assertEquals(AgentTaskState.QUEUED, requireNotNull(dao.run(resumable.runId)).state)

        assertTrue(dao.cancel(resumable.runId, 2_002))
        insertTask("workflow-started", now = 3_000, scheduledFor = 3_000)
        val unresolved = requireNotNull(dao.claimNextQueued("worker", 3_000, 4_000))
        assertTrue(dao.markRunning(unresolved.runId, "worker", "runtime-w2", 3_000, 4_000))
        assertTrue(
            dao.saveWorkflowCheckpoint(
                unresolved.runId,
                "worker",
                WorkflowCheckpoint(stepStarted = true, workflowStartedAt = 3_000),
                3_100,
            ),
        )
        dao.recoverExpiredLeases(4_001)
        val failed = requireNotNull(dao.run(unresolved.runId))
        assertEquals(AgentTaskState.FAILED, failed.state)
        assertEquals("WORKFLOW_STEP_UNCONFIRMED", failed.errorCode)
    }

    @Test
    fun missedRunPoliciesMaterializeDurableRunsWithIdempotency() = runBlocking {
        insertTask("run-once", now = 1_000, scheduledFor = 1_000, policy = MissedRunPolicy.RUN_ONCE)
        insertTask("skip", now = 1_000, scheduledFor = 2_000, policy = MissedRunPolicy.SKIP)
        insertTask("ask", now = 1_000, scheduledFor = 3_000, policy = MissedRunPolicy.ASK_USER)
        var sequence = 0
        val idFactory = { "generated-${sequence++}" }

        val summary = dao.materializeDueSchedules(130_000, runIdFactory = idFactory, attentionIdFactory = idFactory)

        assertEquals(0, summary.queuedRuns)
        assertEquals(3, summary.attentionRuns)
        for (id in listOf("generated-0", "generated-2", "generated-4")) {
            assertEquals(AgentTaskState.WAITING_INPUT, requireNotNull(dao.run(id)).state)
        }
        assertEquals(3, dao.openAttention().size)
        assertNull(dao.claimNextQueued("owner", 130_000, 140_000, 1))
        val repeated = dao.materializeDueSchedules(130_000, runIdFactory = idFactory, attentionIdFactory = idFactory)
        assertEquals(0, repeated.attentionRuns)
        assertEquals(3, dao.openAttention().size)
        assertTrue(dao.queueMissedRun("generated-0", 130_001))
        assertFalse(dao.queueMissedRun("generated-0", 130_002))
        assertEquals("generated-0", dao.claimNextQueued("owner", 130_002, 140_000, 1)?.runId)
        assertEquals(2, dao.openAttention().size)
        assertNull(requireNotNull(dao.schedule("run-once-schedule")).nextRunAt)
        assertNull(requireNotNull(dao.schedule("skip-schedule")).nextRunAt)
        assertNull(requireNotNull(dao.schedule("ask-schedule")).nextRunAt)
    }

    @Test
    fun dismissedTaskAlertsStayDismissedAndResolvedAlertsDisappear() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        val manager = requireNotNull(context.getSystemService(android.app.NotificationManager::class.java))
        val notifications = org.robolectric.Shadows.shadowOf(manager)
        insertTask("ask", now = 1_000, scheduledFor = 1_000, policy = MissedRunPolicy.ASK_USER)
        insertTask("skip", now = 1_000, scheduledFor = 2_000, policy = MissedRunPolicy.SKIP)
        var sequence = 0
        val ids = { "posted-${sequence++}" }
        dao.materializeDueSchedules(130_000, runIdFactory = ids, attentionIdFactory = ids)
        val (first, second) = dao.openAttention()
        notifications.setNotificationsEnabled(false)
        TaskAttentionNotifications.showOpen(context, dao)
        assertNull(notifications.getNotification(first.id, 0))
        notifications.setNotificationsEnabled(true)
        TaskAttentionNotifications.showOpen(context, dao)
        assertEquals(1, requireNotNull(notifications.getNotification(first.id, 0)).actions.size)
        assertNotNull(notifications.getNotification(second.id, 0))
        manager.cancel(first.id, 0)
        assertTrue(dao.queueMissedRun(second.runId, 130_001))
        TaskAttentionNotifications.showOpen(context, dao)
        assertNull(notifications.getNotification(first.id, 0))
        assertNull(notifications.getNotification(second.id, 0))
    }

    @Test
    fun inputRequestCannotBeAcceptedAsMissedRun() = runBlocking {
        insertTask("input-task", now = 1_000, scheduledFor = 1_000, policy = MissedRunPolicy.ASK_USER)
        dao.materializeDueSchedules(1_000, runIdFactory = { "input-run" }, attentionIdFactory = { "unused" })
        val claim = requireNotNull(dao.claimNextQueued("owner", 1_001, 10_000, 1))
        assertTrue(dao.markRunning(claim.runId, "owner", "runtime", 1_002, 10_000))
        assertTrue(dao.waitForAttention("input-run", "owner", AgentTaskState.WAITING_INPUT,
            AgentTaskAttentionKind.INPUT_REQUIRED, "input-attention", "input", "prompt", 1_003))
        assertFalse(dao.queueMissedRun("input-run", 1_004))
        assertEquals(AgentTaskState.WAITING_INPUT, requireNotNull(dao.run("input-run")).state)
    }

    @Test
    fun catchUpWatermarkDoesNotReplayOlderRecurringSlots() = runBlocking {
        val first = 1_000L
        val next = first + 15 * 60_000L
        dao.insertScheduledTask(
            definition = AgentTaskDefinitionEntity(
                id = "daily-definition",
                title = "daily",
                runKind = AgentTaskRunKind.CHAT,
                targetId = "conversation-1",
                promptTemplate = "Daily task",
                createdAt = first,
                updatedAt = first,
            ),
            schedule = AgentTaskScheduleEntity(
                id = "daily-schedule",
                definitionId = "daily-definition",
                kind = AgentScheduleKind.INTERVAL,
                startAt = first,
                endAt = null,
                intervalMinutes = 15,
                localHour = null,
                localMinute = null,
                weekdaysMask = null,
                timeZoneId = "UTC",
                missedRunPolicy = MissedRunPolicy.RUN_ONCE,
                lastScheduledFor = null,
                nextRunAt = first,
                paused = false,
                revision = 0,
                createdAt = first,
                updatedAt = first,
            ),
        )
        var sequence = 0
        val idFactory = { "catch-up-${sequence++}" }

        dao.materializeDueSchedules(first + 120_000L, runIdFactory = idFactory, attentionIdFactory = idFactory)
        val advanced = requireNotNull(dao.schedule("daily-schedule"))
        assertEquals(next, advanced.nextRunAt)
        assertEquals(first + 120_000L, advanced.lastScheduledFor)

        dao.materializeDueSchedules(next, runIdFactory = idFactory, attentionIdFactory = idFactory)
        val secondRun = requireNotNull(dao.run("catch-up-2"))
        assertEquals(next, secondRun.scheduledFor)
    }

    @Test
    fun coordinatorPassesUserContinuationAndCompletesResumedRun() = runBlocking {
        insertTask("coordinated", now = 1_000)
        dao.setSchedulePausedRow("coordinated-schedule", paused = true, nextRunAt = null, now = 1_000)
        val requests = mutableListOf<AgentTaskExecutionRequest>()
        var runnerCall = 0
        val kernel = NexoJobKernel(InMemoryJobKernelStore(), clock = { 1_000 })
        val jobId = "task:coordinated-run"
        val coordinator = AgentTaskCoordinator(
            dao = dao,
            jobKernel = kernel,
            runner = AgentTaskRunner { request ->
                assertEquals(JobState.RUNNING, kernel.store.get(jobId)?.state)
                assertNotNull(kernel.store.getLease(jobId))
                requests += request
                if (runnerCall++ == 0) {
                    AgentTaskExecutionResult.InputRequired("Confirm the target")
                } else {
                    AgentTaskExecutionResult.Succeeded("runtime:44")
                }
            },
            ownerId = "coordinator",
            clock = { 1_000 },
            idFactory = { "attention-id" },
        )

        val tick = coordinator.tick()
        assertEquals(1, tick.executedRuns)
        assertEquals(AgentTaskState.WAITING_INPUT, requireNotNull(dao.run("coordinated-run")).state)
        assertEquals(1, dao.openAttention().size)

        assertEquals(JobState.WAITING, kernel.store.get(jobId)?.state)
        assertNull(kernel.store.getLease(jobId))
        assertTrue(coordinator.resumeWaiting("coordinated-run", "Use the current conversation"))
        assertEquals(JobState.SUCCEEDED, kernel.store.get(jobId)?.state)
        assertNull(kernel.store.getLease(jobId))
        assertEquals(2, requests.size)
        assertEquals("Use the current conversation", requests[1].continuationInput)
        assertEquals(AgentTaskState.SUCCEEDED, requireNotNull(dao.run("coordinated-run")).state)
    }

    @Test
    fun expiredConditionEndsBothTheTaskAndTheKernelLease() = runBlocking {
        insertTask("condition-expiry", now = 1_000)
        dao.setSchedulePausedRow("condition-expiry-schedule", true, null, 1_000)
        val now = 86_401_000L
        val kernel = NexoJobKernel(InMemoryJobKernelStore(), clock = { now })
        val coordinator = AgentTaskCoordinator(
            dao = dao, clock = { now }, jobKernel = kernel,
            runner = AgentTaskRunner { AgentTaskExecutionResult.Deferred() },
        )
        assertEquals(1, coordinator.tick().executedRuns)
        assertEquals(AgentTaskState.FAILED, dao.run("condition-expiry-run")?.state)
        assertEquals("CONDITION_EXPIRED", dao.run("condition-expiry-run")?.errorCode)
        val jobId = "task:condition-expiry-run"
        assertEquals(JobState.FAILED, kernel.store.get(jobId)?.state)
        assertEquals("CONDITION_EXPIRED", kernel.store.get(jobId)?.errorCode)
        assertNull(kernel.store.getLease(jobId))
    }

    @Test
    fun deferredWorkflowWaitUsesExactDeadlineAndResumesFromCheckpoint() = runBlocking {
        insertTask("persistent-wait", now = 1_000)
        dao.setSchedulePausedRow("persistent-wait-schedule", paused = true, nextRunAt = null, now = 1_000)
        var now = 1_000L
        var calls = 0
        val checkpoints = mutableListOf<WorkflowCheckpoint>()
        val coordinator = AgentTaskCoordinator(
            dao = dao,
            runner = AgentTaskRunner { request ->
                checkpoints += request.workflowCheckpoint
                if (calls++ == 0) {
                    val waiting = request.workflowCheckpoint.copy(
                        nextStepIndex = 1,
                        waitUntil = 6_000L,
                        workflowStartedAt = 1_000L,
                    )
                    assertTrue(dao.saveWorkflowCheckpoint(request.taskRunId, request.executionOwner, waiting, now))
                    AgentTaskExecutionResult.Deferred(
                        delayMillis = waiting.waitUntil!! - now,
                        reason = "等待步骤",
                        wakeAtEpochMillis = waiting.waitUntil,
                    )
                } else {
                    AgentTaskExecutionResult.Succeeded("resumed")
                }
            },
            ownerId = "coordinator",
            clock = { now },
            idFactory = { "persistent-wait-id" },
        )

        assertEquals(1, coordinator.tick().executedRuns)
        val waiting = requireNotNull(dao.run("persistent-wait-run"))
        assertEquals(AgentTaskState.QUEUED, waiting.state)
        assertEquals(6_000L, waiting.scheduledFor)
        assertEquals(6_000L, WorkflowCheckpoint.parse(waiting.workflowCheckpointJson).waitUntil)

        now = 6_000L
        assertEquals(1, coordinator.tick().executedRuns)
        assertEquals(AgentTaskState.SUCCEEDED, requireNotNull(dao.run("persistent-wait-run")).state)
        assertEquals(2, checkpoints.size)
        assertEquals(0, checkpoints[0].nextStepIndex)
        assertEquals(1, checkpoints[1].nextStepIndex)
        assertEquals(6_000L, checkpoints[1].waitUntil)
        assertTrue(checkpoints[1].definitionFingerprint != null)
    }

    @Test
    fun retryDecisionUsesLatestDurableCursorAndNeverCopiesAnApprovalOrRemoteDispatch() = runBlocking {
        for (id in listOf("started", "approval", "remote", "advanced")) {
            insertTask(id, now = 1_000)
            dao.setSchedulePausedRow("$id-schedule", paused = false, nextRunAt = null, now = 1_000)
            val coordinator = AgentTaskCoordinator(
                dao = dao,
                runner = AgentTaskRunner { request ->
                    if (id == "remote") {
                        assertTrue(dao.recordA2ADispatchIntent(request.taskRunId, "peer", "sent", 1, 1_000))
                    } else {
                        val cursor = request.workflowCheckpoint.copy(
                            nextStepIndex = 1, stepStarted = id == "started",
                            pendingApprovalId = if (id == "approval") "auto-appr-pending" else null,
                        )
                        assertTrue(dao.saveWorkflowCheckpoint(request.taskRunId, request.executionOwner, cursor, 1_000))
                    }
                    AgentTaskExecutionResult.Failed("IO_ERROR", "result unavailable", retryable = true)
                },
                clock = { 1_000 },
                initialRetryDelayMillis = 10_000,
            )
            assertEquals(1, coordinator.tick().executedRuns)
            val runs = dao.runsForDefinition("$id-definition").sortedBy { it.attempt }
            assertEquals(AgentTaskState.FAILED, runs.first().state)
            if (id == "advanced") {
                assertEquals(2, runs.size)
                assertEquals(AgentTaskState.QUEUED, runs.last().state)
                assertEquals(1, WorkflowCheckpoint.parse(runs.last().workflowCheckpointJson).nextStepIndex)
            } else {
                assertEquals(id, 1, runs.size)
            }
        }
    }

    @Test
    fun retryableFailuresBackOffAndRecordAttentionWithoutPausingRecurringSchedule() = runBlocking {
        insertTask("retrying", now = 1_000, scheduledFor = 1_000)
        dao.setSchedulePausedRow(
            scheduleId = "retrying-schedule",
            paused = false,
            nextRunAt = null,
            now = 1_000,
        )
        var now = 1_000L
        var ids = 0
        val coordinator = AgentTaskCoordinator(
            dao = dao,
            runner = AgentTaskRunner {
                AgentTaskExecutionResult.Failed(
                    code = "TRANSIENT_NETWORK",
                    message = "network unavailable",
                    retryable = true,
                )
            },
            ownerId = "coordinator",
            clock = { now },
            idFactory = { "generated-${ids++}" },
            maxAttempts = 3,
            initialRetryDelayMillis = 10_000,
        )

        repeat(3) { index ->
            coordinator.tick()
            if (index == 0) now = 11_000
            if (index == 1) now = 31_000
        }

        val runs = dao.runsForDefinition("retrying-definition").sortedBy { it.attempt }
        assertEquals(listOf(1, 2, 3), runs.map { it.attempt })
        assertEquals(listOf(1_000L, 11_000L, 31_000L), runs.map { it.scheduledFor })
        assertTrue(runs.all { it.state == AgentTaskState.FAILED })
        assertEquals(2, runs.count { run -> dao.events(run.id).any { it.eventType == "RETRY_QUEUED" } })
        assertTrue(runs.last().let { run ->
            dao.events(run.id).any { it.eventType == "RETRY_EXHAUSTED_ATTENTION" }
        })
        assertFalse(requireNotNull(dao.schedule("retrying-schedule")).paused)
        val attention = dao.openAttention().single { it.runId == runs.last().id }
        assertEquals(AgentTaskAttentionKind.RETRY_REQUIRED, attention.kind)
    }

    @Test
    fun eventTriggeredRunsRetryWithExponentialBackoffWithoutSchedule() = runBlocking {
        dao.insertDefinition(
            AgentTaskDefinitionEntity(
                id = "event-def",
                title = "Event task",
                runKind = AgentTaskRunKind.CHAT,
                targetId = "default",
                promptTemplate = "Run on charge",
                createdAt = 1_000,
                updatedAt = 1_000,
            ),
        )
        dao.insertRunIfAbsent(
            AgentTaskRunEntity(
                id = "event-run-1",
                definitionId = "event-def",
                scheduleId = null,
                scheduledFor = 1_000,
                attempt = 1,
                idempotencyKey = "event:charging:1",
                state = AgentTaskState.QUEUED,
                createdAt = 1_000,
                updatedAt = 1_000,
            ),
        )
        var now = 1_000L
        var ids = 0
        var calls = 0
        val coordinator = AgentTaskCoordinator(
            dao = dao,
            runner = AgentTaskRunner {
                calls++
                if (calls < 3) {
                    AgentTaskExecutionResult.Failed("TRANSIENT_NETWORK", "offline", retryable = true)
                } else {
                    AgentTaskExecutionResult.Succeeded("ok-on-3rd")
                }
            },
            ownerId = "coordinator",
            clock = { now },
            idFactory = { "ev-gen-${ids++}" },
            maxAttempts = 3,
            initialRetryDelayMillis = 10_000,
        )

        coordinator.tick()
        now = 11_000
        coordinator.tick()
        now = 31_000
        coordinator.tick()

        val runs = dao.runsForDefinition("event-def").sortedBy { it.attempt }
        assertEquals(listOf(1, 2, 3), runs.map { it.attempt })
        assertEquals(AgentTaskState.SUCCEEDED, runs.last().state)
        assertTrue(dao.openAttention().isEmpty())
    }

    @Test
    fun manualRunSucceedsWhenDefinitionIsPausedOrPriorRunWaitsForInput() = runBlocking {
        dao.insertDefinition(
            AgentTaskDefinitionEntity(
                id = "paused-def",
                title = "Paused task",
                runKind = AgentTaskRunKind.CHAT,
                targetId = "default",
                promptTemplate = "Manual test",
                enabled = false,
                createdAt = 1_000,
                updatedAt = 1_000,
            ),
        )
        dao.insertRunIfAbsent(
            AgentTaskRunEntity(
                id = "waiting-prior",
                definitionId = "paused-def",
                scheduleId = null,
                scheduledFor = 1_000,
                attempt = 1,
                idempotencyKey = "schedule:prior:1",
                state = AgentTaskState.WAITING_INPUT,
                createdAt = 1_000,
                updatedAt = 1_000,
            ),
        )
        val manualRunId = AgentTaskRepository(dao, clock = { 2_000 }).runNow("paused-def")
        assertNotNull(manualRunId)
        assertEquals(manualRunId, dao.nextClaimableRunId(2_000))
    }

    @Test
    fun defaultConcurrencyIsThreeAndMissedRunFormatsHumanReadableTime() = runBlocking {
        assertEquals(3, AgentTaskSchedulerSettings.DEFAULT_MAX_CONCURRENT_RUNS)
        val epoch = Instant.parse("2026-12-06T08:30:00Z").toEpochMilli()
        insertTask("missed-fmt", now = epoch, scheduledFor = epoch, policy = MissedRunPolicy.ASK_USER)
        dao.materializeDueSchedules(
            now = epoch + 180_000L,
            runIdFactory = { "missed-fmt-run" },
            attentionIdFactory = { "missed-fmt-att" },
        )
        val attention = dao.openAttention().single { it.id == "missed-fmt-att" }
        assertTrue("Expected formatted timestamp in body: ${attention.body}", attention.body.contains("2026-12-06 08:30"))
        assertFalse("Must not contain raw epoch millis: ${attention.body}", attention.body.contains(epoch.toString()))
    }

    @Test
    fun configuredConcurrencyCapRunsEligibleTasksInParallelAndLeavesTheRestQueued() = runBlocking {
        insertTask("parallel-a", now = 1_000, scheduledFor = 1_000)
        insertTask("parallel-b", now = 1_000, scheduledFor = 1_000)
        insertTask("parallel-c", now = 1_000, scheduledFor = 1_000)
        dao.insertRunIfAbsent(
            AgentTaskRunEntity(
                id = "parallel-a-second-run",
                definitionId = "parallel-a-definition",
                scheduleId = null,
                scheduledFor = 1_000,
                attempt = 1,
                idempotencyKey = "manual:parallel-a-second",
                state = AgentTaskState.QUEUED,
                createdAt = 1_000,
                updatedAt = 1_000,
            ),
        )
        listOf("parallel-a", "parallel-b", "parallel-c").forEach { id ->
            dao.setSchedulePausedRow("$id-schedule", paused = true, nextRunAt = null, now = 1_000)
        }
        val active = AtomicInteger()
        val maxActive = AtomicInteger()
        val coordinator = AgentTaskCoordinator(
            dao = dao,
            runner = AgentTaskRunner {
                val current = active.incrementAndGet()
                maxActive.updateAndGet { previous -> maxOf(previous, current) }
                delay(100)
                active.decrementAndGet()
                AgentTaskExecutionResult.Succeeded("parallel-result")
            },
            ownerId = "coordinator",
            clock = { 1_000 },
            maxConcurrentRuns = 3,
        )

        val summary = coordinator.tick(maxRuns = 4)

        assertEquals(3, summary.executedRuns)
        assertEquals(3, maxActive.get())
        assertEquals(AgentTaskState.SUCCEEDED, requireNotNull(dao.run("parallel-a-run")).state)
        assertEquals(AgentTaskState.SUCCEEDED, requireNotNull(dao.run("parallel-b-run")).state)
        assertEquals(AgentTaskState.SUCCEEDED, requireNotNull(dao.run("parallel-c-run")).state)
        assertEquals(AgentTaskState.QUEUED, requireNotNull(dao.run("parallel-a-second-run")).state)
    }

    @Test
    fun runDeadlineFailsClosedAndCancelsRuntimeWithoutQueueingARetry() = runBlocking {
        insertTask("deadline", now = 1_000)
        dao.setSchedulePausedRow("deadline-schedule", paused = true, nextRunAt = null, now = 1_000)
        val cleanupEntered = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val cancellationRequested = CompletableDeferred<Unit>()
        val releaseCancellation = CompletableDeferred<Unit>()
        val kernel = NexoJobKernel(InMemoryJobKernelStore(), clock = { 1_000 })
        val coordinator = AgentTaskCoordinator(
            dao = dao, jobKernel = kernel,
            runner = AgentTaskRunner {
                try { awaitCancellation() } finally {
                    withContext(NonCancellable) { cleanupEntered.complete(Unit); releaseCleanup.await() }
                }
            },
            ownerId = "coordinator",
            clock = { 1_000 },
            runtimeCanceller = AgentTaskRuntimeCanceller {
                cancellationRequested.complete(Unit)
                releaseCancellation.await()
            },
            runTimeoutMillis = 500,
        )

        val tick = launch { assertEquals(1, coordinator.tick().executedRuns) }
        try {
            withTimeout(4_000) { cleanupEntered.await(); cancellationRequested.await() }
            assertEquals(AgentTaskState.FAILED, dao.run("deadline-run")?.state)
            assertNull(dao.lease("deadline-run"))
            assertEquals(JobState.FAILED, kernel.store.get("task:deadline-run")?.state)
            assertNull(kernel.store.getLease("task:deadline-run"))
            assertTrue(tick.isActive)
        } finally {
            releaseCleanup.complete(Unit)
            releaseCancellation.complete(Unit)
            tick.join()
        }

        val run = requireNotNull(dao.run("deadline-run"))
        assertEquals(AgentTaskState.FAILED, run.state)
        assertEquals("RUN_TIMEOUT", run.errorCode)
        assertTrue(cancellationRequested.isCompleted)
        assertEquals(1, dao.runsForDefinition("deadline-definition").size)
    }

    @Test fun workerCancellationSettlesOwnedRunBeforeRunnerCleanupFinishes() = runBlocking {
        insertTask("interrupted", 1_000)
        dao.setSchedulePausedRow("interrupted-schedule", true, null, 1_000)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cancelCalled = CompletableDeferred<String>()
        val task = AgentTaskCoordinator(dao, AgentTaskRunner {
            entered.complete(Unit)
            try { awaitCancellation() } finally { withContext(NonCancellable) { release.await() } }
        }, clock = { 1_000 }, runtimeCanceller = AgentTaskRuntimeCanceller { cancelCalled.complete(it) })
        val tick = launch { task.tick() }
        try {
            withTimeout(4_000) { entered.await() }
            val runtimeId = dao.run("interrupted-run")?.localRunId
            tick.cancel()
            assertEquals(runtimeId, withTimeout(4_000) { cancelCalled.await() })
            assertEquals("RUN_INTERRUPTED", dao.run("interrupted-run")?.errorCode)
            assertNull(dao.lease("interrupted-run"))
            assertEquals(1, dao.runsForDefinition("interrupted-definition").size)
        } finally { release.complete(Unit); tick.join() }
    }

    @Test fun lostCallbackRecoversFromRealRuntimeOutboxWithoutExecutingAgain() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val runId = "lost-callback-${System.nanoTime()}"
        insertTask("lost-callback", 1_000)
        dao.setSchedulePausedRow("lost-callback-schedule", true, null, 1_000)
        val claim = requireNotNull(dao.claimNextQueued("old-owner", 1_000, 2_000))
        assertTrue(dao.markRunning(claim.runId, "old-owner", runId, 1_100, 2_000))
        val result = AgentRuntimeWire.RunResult(runId, true, "durable output")
        val completed = AgentRuntimeWire.CompletedRun(
            AgentRuntimeWire.EntryHandoff(runId, AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE, claim.definitionId),
            result, 1_900,
        )
        assertTrue(AgentRuntimeResultStore.add(context, completed))
        try {
            val store = AgentTaskResultStore(context)
            assertNull(store.read(runId, claim.runId))
            var acknowledgements = 0
            val runner = object : AgentTaskRunner {
                override suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult =
                    error("Recovery must not execute the scheduled action")
                override suspend fun readTerminalResult(runtimeRunId: String, definitionId: String) =
                    AgentRuntimeResultStore.readScheduledResult(context, runtimeRunId, definitionId)
                override suspend fun acknowledge(result: AgentTaskExecutionResult) {
                    assertEquals(AgentTaskState.SUCCEEDED, dao.run(claim.runId)?.state)
                    assertEquals("durable output", store.read(runId, claim.runId)?.content)
                    acknowledgements++
                }
            }
            val coordinator = AgentTaskCoordinator(dao, runner, clock = { 2_001 }, resultStore = store)
            assertEquals(1, coordinator.tick().recovery.recoveredReceiptRuns)
            assertEquals(0, coordinator.tick().recovery.recoveredReceiptRuns)
            assertEquals(1, acknowledgements)
            assertNull(dao.lease(claim.runId))
            assertEquals(runId, dao.run(claim.runId)?.resultRef)
        } finally { AgentRuntimeResultStore.remove(context, runId) }
    }

    @Test fun unconfirmedDeliveryReconcilesLateOwnedOutboxReceiptWithoutAnotherExecution() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val runtimeId = "late-owned-runtime"
        val taskId = "late-owned"
        insertTask(taskId, 1_000)
        dao.setSchedulePausedRow("$taskId-schedule", true, null, 1_000)
        val store = AgentTaskResultStore(context)
        val executions = AtomicInteger()
        val acknowledgements = AtomicInteger()
        val runner = object : AgentTaskRunner {
            override suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult {
                assertEquals(1, executions.incrementAndGet())
                assertNull(readTerminalResult(request.runtimeRunId, request.definitionId))
                // The first lookup lost the race with the outbox writer after Binder delivery failed.
                assertTrue(AgentRuntimeResultStore.add(context, AgentRuntimeWire.CompletedRun(
                    AgentRuntimeWire.EntryHandoff(runtimeId, AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE, request.definitionId),
                    AgentRuntimeWire.RunResult(runtimeId, true, "late durable output"),
                    1_000,
                )))
                return AgentTaskExecutionResult.Failed(RUNTIME_RESULT_UNCONFIRMED, "delivery unknown")
            }

            override suspend fun readTerminalResult(runtimeRunId: String, definitionId: String) =
                AgentRuntimeResultStore.readScheduledResult(context, runtimeRunId, definitionId)

            override suspend fun acknowledge(result: AgentTaskExecutionResult) {
                assertEquals(AgentTaskState.SUCCEEDED, dao.run("$taskId-run")?.state)
                assertNull(dao.lease("$taskId-run"))
                assertEquals("late durable output", store.read(runtimeId, "$taskId-run")?.content)
                assertEquals(runtimeId, (result as AgentTaskExecutionResult.Succeeded).runtimeResultId)
                acknowledgements.incrementAndGet()
            }
        }
        try {
            val coordinator = AgentTaskCoordinator(dao, runner, clock = { 1_000 }, idFactory = { runtimeId }, resultStore = store)
            assertEquals(1, coordinator.tick().executedRuns)
            assertEquals(0, coordinator.tick().executedRuns)
            assertEquals(1, executions.get())
            assertEquals(1, acknowledgements.get())
            assertEquals(runtimeId, dao.run("$taskId-run")?.resultRef)
            assertEquals(1, dao.events("$taskId-run").count { it.eventType == "RECEIPT_RECOVERED_SUCCEEDED" })
        } finally { AgentRuntimeResultStore.remove(context, runtimeId) }
    }

    @Test fun unconfirmedDeliveryWithNoMatchingReceiptFailsClosedWithoutAcknowledgementOrRetry() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        // Leave the schedule active so a retry would be possible if this failure were misclassified.
        insertTask("unknown-delivery", 1_000)
        dao.setSchedulePausedRow("unknown-delivery-schedule", false, 10_000, 1_000)
        val executions = AtomicInteger()
        val acknowledgements = AtomicInteger()
        val runner = object : AgentTaskRunner {
            override suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult {
                executions.incrementAndGet()
                return AgentTaskExecutionResult.Failed(RUNTIME_RESULT_UNCONFIRMED, "delivery unknown")
            }
            override suspend fun readTerminalResult(runtimeRunId: String, definitionId: String) =
                AgentRuntimeWire.RunResult("another-attempt", true, "not this run")
            override suspend fun acknowledge(result: AgentTaskExecutionResult) { acknowledgements.incrementAndGet() }
        }
        val coordinator = AgentTaskCoordinator(dao, runner, clock = { 1_000 }, idFactory = { "ambiguous-runtime" },
            resultStore = AgentTaskResultStore(context))
        assertEquals(1, coordinator.tick().executedRuns)
        assertEquals(0, coordinator.tick().executedRuns)
        assertEquals(1, executions.get())
        assertEquals(0, acknowledgements.get())
        val run = dao.runsForDefinition("unknown-delivery-definition").single()
        assertEquals(AgentTaskState.FAILED, run.state)
        assertEquals(RUNTIME_RESULT_UNCONFIRMED, run.errorCode)
        assertNull(run.resultRef)
        assertNull(dao.lease(run.id))
    }

    @Test fun ambiguousSubmitCanCompleteFromInitiallyEmptyOutbox() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        insertTask("late-empty", 1_000)
        dao.setSchedulePausedRow("late-empty-schedule", true, null, 1_000)
        var now = 1_000L
        var submissions = 0
        val runtime = "late-empty-runtime"
        val store = AgentTaskResultStore(context)
        val coordinator = AgentTaskCoordinator(dao, AgentTaskRunner {
            submissions++
            AgentTaskExecutionResult.Failed(RUNTIME_RESULT_UNCONFIRMED, "unknown delivery")
        }, clock = { now }, idFactory = { runtime }, resultStore = store)
        assertEquals(1, coordinator.tick().executedRuns)
        val pending = requireNotNull(dao.run("late-empty-run"))
        assertEquals(AgentTaskState.RUNNING, pending.state)
        assertEquals(runtime, pending.localRunId)
        store.save(pending.id, AgentRuntimeWire.RunResult(runtime, true, "accepted once"))
        now = requireNotNull(dao.lease(pending.id)).expiresAt
        assertEquals(1, coordinator.tick().recovery.recoveredReceiptRuns)
        assertEquals(AgentTaskState.SUCCEEDED, dao.run(pending.id)?.state)
        assertEquals(1, submissions)
        assertNull(dao.lease(pending.id))
    }

    @Test fun firstQueueTimestampUsesPersistedMissedRunAcceptanceInsteadOfCreation() = runBlocking {
        insertTask("ask", now = 1_000, scheduledFor = 1_000, policy = MissedRunPolicy.ASK_USER)
        assertEquals(1, dao.materializeDueSchedules(121_000, runIdFactory = { "missed-run" }, attentionIdFactory = { "attention" }).attentionRuns)
        assertNull(dao.claimNextQueued("worker", 130_000, 140_000))
        assertTrue(dao.queueMissedRun("missed-run", 131_000))
        val claim = requireNotNull(dao.claimNextQueued("worker", 132_000, 140_000))
        assertEquals(131_000L, claim.firstQueuedAt)
        assertTrue(dao.markRunning(claim.runId, "worker", "missed-runtime", 133_000, 140_000))
        assertTrue(dao.defer(claim.runId, "worker", 134_000, 133_000))
        assertNull(requireNotNull(dao.claimNextQueued("worker", 134_000, 140_000)).firstQueuedAt)
    }

    @Test fun deadlineReconcilesDurableResultWhileLeaseIsStillOwned() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val runtimeId = "deadline-receipt-${System.nanoTime()}"
        val store = AgentTaskResultStore(context)
        insertTask("deadline-receipt", 1_000)
        dao.setSchedulePausedRow("deadline-receipt-schedule", true, null, 1_000)
        val completed = AgentRuntimeWire.CompletedRun(
            AgentRuntimeWire.EntryHandoff(runtimeId, AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE, "deadline-receipt-definition"),
            AgentRuntimeWire.RunResult(runtimeId, true, "durable deadline output"),
            1_001,
        )
        assertTrue(AgentRuntimeResultStore.add(context, completed))
        try {
            val executions = AtomicInteger()
            val runtimeCancels = AtomicInteger()
            var acknowledgements = 0
            val runner = object : AgentTaskRunner {
                override suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult {
                    executions.incrementAndGet()
                    awaitCancellation() // The Runtime has stored the result, but delivery is stuck.
                }

                override suspend fun readTerminalResult(runtimeRunId: String, definitionId: String) =
                    AgentRuntimeResultStore.readScheduledResult(context, runtimeRunId, definitionId)

                override suspend fun acknowledge(result: AgentTaskExecutionResult) {
                    assertEquals(runtimeId, (result as AgentTaskExecutionResult.Succeeded).runtimeResultId)
                    assertEquals(AgentTaskState.SUCCEEDED, dao.run("deadline-receipt-run")?.state)
                    assertEquals("durable deadline output", store.read(runtimeId, "deadline-receipt-run")?.content)
                    assertNull(dao.lease("deadline-receipt-run"))
                    AgentRuntimeResultStore.remove(context, runtimeId, AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE)
                    acknowledgements++
                }
            }
            val kernel = NexoJobKernel(InMemoryJobKernelStore(), clock = { 1_000 })
            val coordinator = AgentTaskCoordinator(
                dao = dao,
                runner = runner,
                jobKernel = kernel,
                ownerId = "current-owner",
                clock = { 1_000 },
                idFactory = { runtimeId },
                runtimeCanceller = AgentTaskRuntimeCanceller { runtimeCancels.incrementAndGet() },
                runTimeoutMillis = 1_000,
                resultStore = store,
            )
            assertEquals(1, withTimeout(6_000) { coordinator.tick() }.executedRuns)
            assertEquals(1, executions.get())
            assertEquals(1, acknowledgements)
            assertEquals(0, runtimeCancels.get())
            assertEquals(runtimeId, dao.run("deadline-receipt-run")?.resultRef)
            assertEquals(JobState.SUCCEEDED, kernel.store.get("task:deadline-receipt-run")?.state)
            assertNull(kernel.store.getLease("task:deadline-receipt-run"))
            assertNull(AgentRuntimeResultStore.readScheduledResult(context, runtimeId, "deadline-receipt-definition"))
            assertEquals(1, dao.runsForDefinition("deadline-receipt-definition").size)
        } finally {
            AgentRuntimeResultStore.remove(context, runtimeId)
        }
    }

    @Test fun stalledAcknowledgementDoesNotHoldTheSchedulerAfterCommit() = runBlocking {
        insertTask("first", 1_000)
        dao.setSchedulePausedRow("first-schedule", true, null, 1_000)
        val executed = mutableListOf<String>()
        val runner = object : AgentTaskRunner {
            override suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult {
                executed.add(request.taskRunId)
                return AgentTaskExecutionResult.Succeeded(request.runtimeRunId, request.taskRunId, request.runtimeRunId)
            }
            override suspend fun acknowledge(result: AgentTaskExecutionResult) {
                if ((result as AgentTaskExecutionResult.Succeeded).output == "first-run") {
                    assertEquals(AgentTaskState.SUCCEEDED, dao.run("first-run")?.state)
                    awaitCancellation()
                }
            }
        }
        val coordinator = AgentTaskCoordinator(dao, runner, clock = { 1_000 }, maxConcurrentRuns = 1)
        withTimeout(8_000) {
            assertEquals(1, coordinator.tick().executedRuns)
            insertTask("next", 1_000)
            dao.setSchedulePausedRow("next-schedule", true, null, 1_000)
            assertEquals(1, coordinator.tick().executedRuns)
        }
        assertEquals(listOf("first-run", "next-run"), executed)
        assertEquals(AgentTaskState.SUCCEEDED, dao.run("next-run")?.state)
        assertNull(dao.lease("first-run"))
    }

    @Test fun recoveryCannotCommitAgainstAnotherOwnerOrRuntimeAttempt() = runBlocking {
        insertTask("ownership", 1_000)
        val claim = requireNotNull(dao.claimNextQueued("current-owner", 1_000, 2_000))
        assertTrue(dao.markRunning(claim.runId, "current-owner", "current-runtime", 1_100, 2_000))
        suspend fun recover(runtimeId: String, now: Long, owner: String? = null, definitionId: String = claim.definitionId) =
            dao.recoverReceipt(claim.runId, definitionId, true, runtimeId, "", "", "", now, owner)

        assertFalse(recover("current-runtime", 1_200))
        assertFalse(recover("current-runtime", 1_200, "old-owner"))
        assertFalse(recover("old-runtime", 2_001))
        assertFalse(recover("current-runtime", 2_001, definitionId = "other-definition"))
        assertFalse(dao.failInterruptedExecution(claim.runId, "current-owner", "old-runtime", "RUN_INTERRUPTED", "", 1_200))
        assertEquals(AgentTaskState.RUNNING, dao.run(claim.runId)?.state)
        assertTrue(dao.cancel(claim.runId, 1_300))
        assertFalse(recover("current-runtime", 2_001))
        assertEquals(AgentTaskState.CANCELED, dao.run(claim.runId)?.state)
    }

    @Test fun resultIsAcknowledgedOnlyAfterSuccessTransactionAndCompleteOutputIsPreserved() = runBlocking {
        insertTask("receipt", 1_000)
        dao.setSchedulePausedRow("receipt-schedule", true, null, 1_000)
        val output = "完整结果".repeat(5_000)
        val context = RuntimeEnvironment.getApplication()
        var acknowledgements = 0
        val runner = object : AgentTaskRunner {
            override suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult {
                AgentTaskResultStore(context).save(request.taskRunId,
                    io.github.mangi.nexo.agent.runtime.AgentRuntimeWire.RunResult(request.runtimeRunId, true, output, reasoningContent = "reasoning"))
                return AgentTaskExecutionResult.Succeeded(request.runtimeRunId, output, request.runtimeRunId)
            }
            override suspend fun acknowledge(result: AgentTaskExecutionResult) {
                assertEquals(AgentTaskState.SUCCEEDED, dao.run("receipt-run")!!.state)
                assertEquals(output, AutomationRepository(database).savedOutput(context, "receipt-run"))
                assertEquals(12_000, org.json.JSONObject(dao.events("receipt-run").last().payloadJson).getString("output").length)
                acknowledgements++
            }
        }
        AgentTaskCoordinator(dao, runner, clock = { 1_000 }).tick()
        assertEquals(1, acknowledgements)
    }

    @Test fun expiredRunningRunUsesCompleteReceiptBeforeGenericLeaseFailure() = runBlocking {
        insertTask("receipt-recovery", 1_000)
        dao.setSchedulePausedRow("receipt-recovery-schedule", true, null, 1_000)
        val claim = requireNotNull(dao.claimNextQueued("old-owner", 1_000, 2_000))
        val runtimeRunId = "runtime-receipt-recovery-${System.nanoTime()}"
        assertTrue(dao.markRunning(claim.runId, "old-owner", runtimeRunId, 1_100, 2_000))

        val context = RuntimeEnvironment.getApplication()
        val output = "已完整返回的自动任务结果"
        val store = AgentTaskResultStore(context)
        store.save(claim.runId, io.github.mangi.nexo.agent.runtime.AgentRuntimeWire.RunResult(
            runId = runtimeRunId,
            ok = true,
            content = output,
        ))
        var acknowledgements = 0
        insertTask("after-receipt", 1_000)
        dao.setSchedulePausedRow("after-receipt-schedule", true, null, 1_000)
        val runner = object : AgentTaskRunner {
            override suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult {
                assertEquals("after-receipt-run", request.taskRunId)
                return AgentTaskExecutionResult.Succeeded(request.runtimeRunId, "next")
            }

            override suspend fun acknowledge(result: AgentTaskExecutionResult) {
                if ((result as AgentTaskExecutionResult.Succeeded).output == "next") return
                assertEquals(AgentTaskState.SUCCEEDED, dao.run(claim.runId)?.state)
                assertEquals(output, AutomationRepository(database).savedOutput(context, claim.runId))
                acknowledgements++
                withTimeout(10) { awaitCancellation() }
            }
        }

        val summary = AgentTaskCoordinator(
            dao = dao,
            runner = runner,
            clock = { 2_001 },
            resultStore = store,
        ).tick()

        assertEquals(1, summary.recovery.recoveredReceiptRuns)
        assertEquals(1, summary.executedRuns)
        assertEquals(AgentTaskState.SUCCEEDED, dao.run("after-receipt-run")?.state)
        val recovered = requireNotNull(dao.run(claim.runId))
        assertEquals(AgentTaskState.SUCCEEDED, recovered.state)
        assertEquals(runtimeRunId, recovered.resultRef)
        assertNull(dao.lease(claim.runId))
        assertTrue(dao.events(claim.runId).any { it.eventType == "RECEIPT_RECOVERED_SUCCEEDED" })
        assertEquals(1, acknowledgements)
    }

    @Test fun unreadableExpiredReceiptAllowsOtherRunsAndRecoversSameAttemptAfterRestart() = runBlocking {
        var now = 2_001L
        val store = AgentTaskResultStore(RuntimeEnvironment.getApplication())
        for (id in listOf("unreadable", "absent", "unrelated")) {
            insertTask(id, 1_000)
            dao.setSchedulePausedRow("$id-schedule", true, null, 1_000)
            if (id != "unrelated") {
                val claim = requireNotNull(dao.claimNextQueued("old", 1_000, 2_000, maxConcurrentRuns = 2))
                assertEquals("$id-run", claim.runId)
                assertTrue(dao.markRunning(claim.runId, "old", "$id-runtime", 1_000, 2_000))
            }
        }
        var available = false
        val executed = mutableListOf<String>()
        val acknowledged = mutableListOf<String>()
        val runner = object : AgentTaskRunner {
            override suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult {
                executed += request.taskRunId
                return AgentTaskExecutionResult.Succeeded("unrelated-output")
            }

            override suspend fun readTerminalResult(runtimeRunId: String, definitionId: String): AgentRuntimeWire.RunResult? {
                if (runtimeRunId == "absent-runtime") return null
                assertEquals("unreadable-runtime", runtimeRunId)
                if (!available) throw java.io.IOException("receipt temporarily unavailable")
                return AgentRuntimeWire.RunResult(runtimeRunId, true, "original output")
            }

            override suspend fun acknowledge(result: AgentTaskExecutionResult) {
                (result as AgentTaskExecutionResult.Succeeded).runtimeResultId?.let { acknowledged += it }
            }
        }
        fun coordinator() = AgentTaskCoordinator(dao, runner, clock = { now }, maxConcurrentRuns = 1, resultStore = store)
        val first = coordinator().tick()
        assertEquals(1, first.executedRuns)
        assertEquals(0, first.recovery.failedRunningRuns)
        assertEquals(AgentTaskState.RUNNING, dao.run("absent-run")?.state)
        assertEquals(AgentTaskState.SUCCEEDED, dao.run("unrelated-run")?.state)
        assertEquals(AgentTaskState.RUNNING, dao.run("unreadable-run")?.state)
        assertEquals("unreadable-runtime", dao.run("unreadable-run")?.localRunId)
        assertTrue(acknowledged.isEmpty())
        val retryAt = requireNotNull(dao.earliestLeaseExpiry())
        assertTrue(retryAt > now)
        available = true
        assertEquals(0, coordinator().tick().recovery.recoveredReceiptRuns)
        now = retryAt
        assertEquals(1, coordinator().tick().recovery.recoveredReceiptRuns)
        assertEquals("original output", store.read("unreadable-runtime", "unreadable-run")?.content)
        assertEquals("LEASE_EXPIRED", dao.run("absent-run")?.errorCode)
        assertEquals("unreadable-runtime", dao.run("unreadable-run")?.resultRef)
        assertNull(dao.lease("unreadable-run"))
        assertEquals(listOf("unrelated-run"), executed)
        assertEquals(listOf("unreadable-runtime"), acknowledged)
    }

    @Test fun cancellationWhileReceiptReadIsDeferredWinsOverLateResult() = runBlocking {
        insertTask("pending-cancel", 1_000)
        dao.setSchedulePausedRow("pending-cancel-schedule", true, null, 1_000)
        val store = AgentTaskResultStore(RuntimeEnvironment.getApplication())
        val runtimeId = "pending-cancel-runtime"
        var now = 1_000L
        var executions = 0
        val runner = object : AgentTaskRunner {
            override suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult {
                executions++
                return AgentTaskExecutionResult.Failed(RUNTIME_RESULT_UNCONFIRMED, "delivery unknown")
            }
            override suspend fun readTerminalResult(runtimeRunId: String, definitionId: String): AgentRuntimeWire.RunResult? =
                throw android.database.sqlite.SQLiteException("receipt database busy")
            override suspend fun acknowledge(result: AgentTaskExecutionResult) { error("Canceled receipt must not be acknowledged") }
        }
        val coordinator = AgentTaskCoordinator(dao, runner, clock = { now }, idFactory = { runtimeId }, resultStore = store)
        assertEquals(1, coordinator.tick().executedRuns)
        assertEquals(AgentTaskState.RUNNING, dao.run("pending-cancel-run")?.state)
        assertEquals(0, dao.executingCount())
        val retryAt = requireNotNull(dao.earliestLeaseExpiry())
        assertTrue(coordinator.cancelRun("pending-cancel-run"))
        store.save("pending-cancel-run", AgentRuntimeWire.RunResult(runtimeId, true, "late output"))
        now = retryAt
        val tick = coordinator.tick()
        assertEquals(0, tick.recovery.recoveredReceiptRuns)
        assertEquals(0, tick.executedRuns)
        assertEquals(AgentTaskState.CANCELED, dao.run("pending-cancel-run")?.state)
        assertNull(dao.lease("pending-cancel-run"))
        assertEquals(1, executions)
    }

    @Test fun timedOutReceiptReadFailsClosedOnlyAfterSuccessfulEmptyLookup() = runBlocking {
        insertTask("read-timeout", 1_000)
        dao.setSchedulePausedRow("read-timeout-schedule", true, null, 1_000)
        val claim = requireNotNull(dao.claimNextQueued("old", 1_000, 2_000))
        assertTrue(dao.markRunning(claim.runId, "old", "read-timeout-runtime", 1_000, 2_000))
        var now = 2_000L
        var reads = 0
        val runner = object : AgentTaskRunner {
            override suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult =
                error("Expired execution must not replay")
            override suspend fun readTerminalResult(runtimeRunId: String, definitionId: String): AgentRuntimeWire.RunResult? {
                if (++reads == 1) withTimeout(1L) { awaitCancellation() }
                return null
            }
            override suspend fun acknowledge(result: AgentTaskExecutionResult) { error("No receipt to acknowledge") }
        }
        val coordinator = AgentTaskCoordinator(dao, runner, clock = { now }, resultStore = AgentTaskResultStore(RuntimeEnvironment.getApplication()))
        assertEquals(0, coordinator.tick().recovery.failedRunningRuns)
        assertEquals(AgentTaskState.RUNNING, dao.run(claim.runId)?.state)
        now = requireNotNull(dao.earliestLeaseExpiry())
        assertEquals(1, coordinator.tick().recovery.failedRunningRuns)
        assertEquals("LEASE_EXPIRED", dao.run(claim.runId)?.errorCode)
        assertNull(dao.lease(claim.runId))
        assertEquals(2, reads)
    }

    @Test fun terminalSuccessCommitFailureReconcilesUnderCurrentLeaseWithoutReplay() = runBlocking {
        assertTerminalCommitFailureReconciles(ok = true)
    }

    @Test fun terminalFailureCommitFailureReconcilesUnderCurrentLeaseWithoutRetry() = runBlocking {
        assertTerminalCommitFailureReconciles(ok = false)
    }

    private suspend fun assertTerminalCommitFailureReconciles(ok: Boolean) {
        insertTask("early-receipt", 1_000)
        dao.setSchedulePausedRow("early-receipt-schedule", true, null, 1_000)
        val state = if (ok) AgentTaskState.SUCCEEDED else AgentTaskState.FAILED
        val event = if (ok) "SUCCEEDED" else "FAILED"
        database.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER reject_normal_terminal_event BEFORE INSERT ON agent_task_events
            WHEN NEW.event_type = '$event' BEGIN SELECT RAISE(ABORT, 'fixture commit failure'); END
        """.trimIndent())
        val store = AgentTaskResultStore(RuntimeEnvironment.getApplication())
        val runtimeId = "early-receipt-${System.nanoTime()}"
        val executions = AtomicInteger()
        var acknowledgements = 0
        val runner = object : AgentTaskRunner {
            override suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult {
                check(executions.incrementAndGet() == 1) { "Recovery must not replay the task" }
                store.save(request.taskRunId, AgentRuntimeWire.RunResult(
                    runId = request.runtimeRunId, ok = ok, content = "output",
                    error = if (ok) null else "fixture failure", failureCode = if (ok) null else "FIXTURE_FAILURE",
                ))
                return if (ok) AgentTaskExecutionResult.Succeeded(runtimeId, "output", runtimeId)
                else AgentTaskExecutionResult.Failed("FIXTURE_FAILURE", "fixture failure", runtimeResultId = runtimeId)
            }

            override suspend fun acknowledge(result: AgentTaskExecutionResult) {
                assertEquals(state, dao.run("early-receipt-run")?.state)
                assertNull(dao.lease("early-receipt-run"))
                acknowledgements++
            }
        }
        val coordinator = AgentTaskCoordinator(dao, runner, clock = { 1_000 }, idFactory = { runtimeId }, resultStore = store)
        assertEquals(1, coordinator.tick().executedRuns)
        val settled = requireNotNull(dao.run("early-receipt-run"))
        assertEquals(state, settled.state)
        assertEquals(1_000L, settled.finishedAt)
        if (ok) assertEquals(runtimeId, settled.resultRef) else assertEquals("FIXTURE_FAILURE", settled.errorCode)
        assertNull(dao.lease(settled.id))
        assertEquals(1, dao.events(settled.id).count { it.eventType == "RECEIPT_RECOVERED_$event" })
        assertEquals(0, coordinator.tick().executedRuns)
        assertEquals(1, dao.runsForDefinition("early-receipt-definition").size)
        assertEquals(1, executions.get())
        assertEquals(1, acknowledgements)
    }

    @Test fun transactionFailureCannotAcknowledgeAndNextTickRecoversReceiptWithoutReplay() = runBlocking {
        insertTask("uncommitted", 1_000)
        dao.setSchedulePausedRow("uncommitted-schedule", true, null, 1_000)
        database.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER reject_success BEFORE INSERT ON agent_task_events
            WHEN NEW.event_type IN ('SUCCEEDED', 'RECEIPT_RECOVERED_SUCCEEDED')
            BEGIN SELECT RAISE(ABORT, 'fixture commit failure'); END
        """.trimIndent())
        val store = AgentTaskResultStore(RuntimeEnvironment.getApplication())
        val runtimeId = "uncommitted-${System.nanoTime()}"
        val executions = AtomicInteger()
        var acknowledgements = 0
        val runner = object : AgentTaskRunner {
            override suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult {
                check(executions.incrementAndGet() == 1) { "Recovery must not replay the task" }
                store.save(request.taskRunId, AgentRuntimeWire.RunResult(request.runtimeRunId, true, "output"))
                return AgentTaskExecutionResult.Succeeded(request.runtimeRunId, "output", request.runtimeRunId)
            }

            override suspend fun acknowledge(result: AgentTaskExecutionResult) {
                assertEquals(AgentTaskState.SUCCEEDED, dao.run("uncommitted-run")?.state)
                assertEquals(runtimeId, (result as AgentTaskExecutionResult.Succeeded).runtimeResultId)
                acknowledgements++
            }
        }
        try {
            AgentTaskCoordinator(dao, runner, clock = { 1_000 }, idFactory = { runtimeId }, resultStore = store).tick()
            org.junit.Assert.fail("Commit must fail")
        } catch (_: android.database.sqlite.SQLiteException) { }
        assertEquals(0, acknowledgements)
        assertEquals("output", store.read(runtimeId, "uncommitted-run")?.content)
        assertEquals(AgentTaskState.RUNNING, dao.run("uncommitted-run")?.state)
        val lease = requireNotNull(dao.lease("uncommitted-run"))
        assertFalse(dao.complete("uncommitted-run", lease.owner, "late", lease.expiresAt))
        assertEquals(AgentTaskState.RUNNING, dao.run("uncommitted-run")?.state)

        database.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_success")
        val recovery = AgentTaskCoordinator(dao, runner, clock = { lease.expiresAt }, resultStore = store).tick()
        assertEquals(1, recovery.recovery.recoveredReceiptRuns)
        assertEquals(0, recovery.executedRuns)
        assertEquals(1, executions.get())
        assertEquals(1, acknowledgements)
        assertEquals(runtimeId, dao.run("uncommitted-run")?.resultRef)
        assertNull(dao.lease("uncommitted-run"))
    }

    @Test fun approvalResumeAndRejectionOnlyAffectTheExactUnstartedWait() = runBlocking {
        suspend fun wait(key: String, started: Boolean, input: Boolean = false): String {
            insertTask(key, 1_000)
            val id = requireNotNull(dao.claimNextQueued("worker", 1_000, 2_000)).runId
            assertTrue(dao.markRunning(id, "worker", "first-$key", 1_000, 2_000))
            val checkpoint = WorkflowCheckpoint(stepStarted = started, pendingApprovalId = "auto-appr-current")
            assertTrue(dao.saveWorkflowCheckpoint(id, "worker", checkpoint, 1_000))
            assertTrue(dao.waitForAttention(
                id, "worker", if (input) AgentTaskState.WAITING_INPUT else AgentTaskState.WAITING_AUTH,
                if (input) AgentTaskAttentionKind.INPUT_REQUIRED else AgentTaskAttentionKind.AUTH_REQUIRED,
                "ask-$key", "Input", "Question", 1_000,
            ))
            return id
        }
        for (id in listOf(wait("started", true), wait("input", false, true))) {
            assertFalse(dao.resumeWaiting(id, "w", "r", 1_100, 3_000, "auto-appr-current"))
            assertFalse(dao.cancelWaitingApproval(id, "auto-appr-current", 1_100))
            assertNull(dao.lease(id))
        }
        val id = wait("decision", false)
        assertFalse(dao.cancelWaitingApproval(id, "auto-appr-old", 1_100))
        assertFalse(dao.resumeWaiting(id, "w", "r", 1_100, 3_000, "auto-appr-old"))
        assertFalse(dao.resumeWaiting(id, "w", "r", 1_100, 3_000))
        assertNull(dao.lease(id))
        assertTrue(dao.resumeWaiting(id, "w", "r", 1_100, 3_000, "auto-appr-current"))
        assertFalse(dao.cancelWaitingApproval(id, "auto-appr-current", 1_100))
        assertEquals("w", dao.lease(id)?.owner)
    }

    @Test fun committedApprovalWaitReconcilesEarlyDecisionAfterCheckpointIsVisible() = runBlocking {
        insertTask("during", 1_000)
        dao.setSchedulePausedRow("during-schedule", true, null, 1_000)
        val ticket = "auto-appr-early"
        var observed = false
        val runner = object : AgentTaskRunner {
            override suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult {
                assertFalse(dao.cancelWaitingApproval(request.taskRunId, ticket, 1_000))
                assertTrue(dao.saveWorkflowCheckpoint(
                    request.taskRunId, request.executionOwner,
                    request.workflowCheckpoint.copy(pendingApprovalId = ticket), 1_000,
                ))
                return AgentTaskExecutionResult.AuthRequired("ask", ticket)
            }

            override suspend fun onApprovalWaiting(runId: String, approvalId: String) {
                assertEquals(AgentTaskState.WAITING_AUTH, dao.run(runId)?.state)
                assertNull(dao.lease(runId))
                observed = dao.cancelWaitingApproval(runId, approvalId, 1_000)
            }
        }
        AgentTaskCoordinator(dao, runner, clock = { 1_000 }).tick()
        assertTrue(observed)
        assertEquals(AgentTaskState.CANCELED, dao.run("during-run")?.state)
    }

    @Test fun cancelStopsActiveOwnerAndDuplicateResumeCreatesNoLease() = runBlocking {
        insertTask("active-cancel", 1_000)
        dao.setSchedulePausedRow("active-cancel-schedule", true, null, 1_000)
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val stopped = kotlinx.coroutines.CompletableDeferred<Unit>()
        var acknowledged = false
        val coordinator = AgentTaskCoordinator(dao, object : AgentTaskRunner {
            override suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult {
                entered.complete(Unit)
                try { kotlinx.coroutines.awaitCancellation() } finally { stopped.complete(Unit) }
            }
            override suspend fun acknowledge(result: AgentTaskExecutionResult) { acknowledged = true }
        }, clock = { 1_000 })
        val tick = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.currentCoroutineContext()).launch { coordinator.tick() }
        kotlinx.coroutines.withTimeout(3_000) { entered.await() }
        assertTrue(coordinator.cancelRun("active-cancel-run"))
        kotlinx.coroutines.withTimeout(3_000) { stopped.await(); tick.join() }
        assertFalse(acknowledged)
        assertFalse(dao.resumeWaiting("active-cancel-run", "new", "invalid", 1_000, 2_000))
        assertNull(dao.lease("active-cancel-run"))
        insertTask("resume-once", 1_000)
        val claim = dao.claimNextQueued("worker", 1_000, 2_000)!!
        assertTrue(dao.markRunning(claim.runId, "worker", "first", 1_000, 2_000))
        assertTrue(dao.waitForAttention(claim.runId, "worker", AgentTaskState.WAITING_INPUT, AgentTaskAttentionKind.INPUT_REQUIRED, "ask", "Input", "Question", 1_000))
        assertTrue(dao.resumeWaiting(claim.runId, "new", "resumed", 1_100, 3_000))
        assertFalse(dao.resumeWaiting(claim.runId, "other", "duplicate", 1_100, 3_000))
        assertEquals("new", dao.lease(claim.runId)!!.owner)
    }

    @Test fun losingLeaseStopsExecutionAndEventsRemainValidJson() = runBlocking {
        insertTask("lease-lost", 1_000)
        dao.setSchedulePausedRow("lease-lost-schedule", true, null, 1_000)
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val stopped = kotlinx.coroutines.CompletableDeferred<Unit>()
        var acknowledged = false
        val coordinator = AgentTaskCoordinator(dao, object : AgentTaskRunner {
            override suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult {
                entered.complete(Unit)
                try { kotlinx.coroutines.awaitCancellation() } finally { stopped.complete(Unit) }
            }
            override suspend fun acknowledge(result: AgentTaskExecutionResult) { acknowledged = true }
        }, ownerId = "owner\"\n", clock = { 1_000 }, leaseDurationMillis = 90)
        val tick = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.currentCoroutineContext()).launch { coordinator.tick() }
        kotlinx.coroutines.withTimeout(3_000) { entered.await() }
        dao.deleteLease("lease-lost-run")
        kotlinx.coroutines.withTimeout(3_000) { stopped.await(); tick.join() }
        assertFalse(acknowledged)
        val events = dao.events("lease-lost-run").map { org.json.JSONObject(it.payloadJson) }
        assertEquals("owner\"\n", events.first().getString("owner"))
        assertTrue(dao.hasUnleasedExecutions())
        assertEquals(1, coordinator.tick().recovery.failedRunningRuns)
        assertEquals("LEASE_MISSING", dao.run("lease-lost-run")?.errorCode)
        assertEquals(0, dao.executingCount())
        assertFalse(dao.hasUnleasedExecutions())
        assertEquals(1, dao.runsForDefinition("lease-lost-definition").size)
    }

    @Test fun blockedDefinitionDoesNotWakeQueuedWorkUntilLeaseExpires() = runBlocking {
        insertTask("blocked", 1_000)
        val claim = dao.claimNextQueued("worker", 1_000, 5_000)!!
        assertTrue(dao.markRunning(claim.runId, "worker", "running", 1_000, 5_000))
        dao.insertRunIfAbsent(dao.run(claim.runId)!!.copy(id = "queued-followup", localRunId = null,
            idempotencyKey = "followup", state = AgentTaskState.QUEUED))
        assertNull(dao.earliestQueuedAt())
        assertEquals(5_000L, dao.earliestLeaseExpiry())
        assertFalse(dao.defer(claim.runId, "worker", 6_000, 5_000, "expired"))
        assertTrue(dao.defer(claim.runId, "worker", 6_000, 1_100, "等\"待\n设备\u0001"))
        assertEquals("等\"待\n设备\u0001", org.json.JSONObject(dao.events(claim.runId).last().payloadJson).getString("reason"))
        assertEquals(1_000L, dao.earliestQueuedAt())
    }

    @Test fun allDeleteEntryPointsRejectActiveTaskUntilItIsDurablyCanceled() = runBlocking {
        insertTask("delete-owner", 1_000)
        val repository = AgentTaskRepository(dao)
        try { repository.delete("delete-owner-definition"); org.junit.Assert.fail("Active task deleted") }
        catch (_: IllegalArgumentException) { }
        assertNotNull(dao.definition("delete-owner-definition"))
        try { AutomationRepository(database).delete("delete-owner-definition"); org.junit.Assert.fail("Active task deleted") }
        catch (_: IllegalArgumentException) { }
        assertTrue(dao.cancel("delete-owner-run", 1_001))
        repository.delete("delete-owner-definition")
        assertNull(dao.definition("delete-owner-definition"))
    }

    @Test fun attentionAndLatestQueriesIncludeRunsOutsideRecentHistory() = runBlocking {
        insertTask("old", 1_000)
        val old = requireNotNull(dao.run("old-run"))
        dao.insertAttention(AgentTaskAttentionEntity("attention-old", old.id, AgentTaskAttentionKind.INPUT_REQUIRED,
            AgentTaskAttentionStatus.OPEN, "Input", "Required", 1_000))
        repeat(105) { index ->
            dao.insertRunIfAbsent(old.copy(id = "new-$index", idempotencyKey = "new-$index",
                scheduledFor = 2_000L + index, createdAt = 2_000L + index, updatedAt = 2_000L + index))
        }
        assertFalse(dao.observeRecentRuns().first().any { it.id == old.id })
        assertEquals(old.id, dao.observeAttentionRuns().first().single().id)
        assertEquals("new-104", dao.observeLatestRuns().first().single().id)
    }

    @Test
    fun combinedSchedulesKeepTheirWakeupButAreNotMaterializedAsStandalone() = runBlocking {
        val now = 1_000L
        val combined = scheduledTask("combined", AgentScheduleRule(AgentScheduleKind.ONCE, now), now)
        val standalone = scheduledTask("standalone", AgentScheduleRule(AgentScheduleKind.ONCE, now + 10), now)
        database.triggerDao().save(AutomationTriggerEntity("enabled", combined.definitionId, "TASK_SUCCEEDED"))
        database.triggerDao().save(AutomationTriggerEntity("disabled", standalone.definitionId, "TASK_SUCCEEDED", enabled = false))

        assertEquals(now, dao.earliestNextRunAt())
        assertEquals(listOf(standalone.scheduleId), dao.dueSchedules(now + 10, 10).map { it.id })
        val result = dao.materializeDueSchedules(now + 10, runIdFactory = { "standalone-run" }, attentionIdFactory = { "attention" })
        assertEquals(1, result.queuedRuns)
        assertEquals(now, dao.earliestNextRunAt())
        assertTrue(dao.runsForDefinition(combined.definitionId).isEmpty())
        assertEquals(AgentTaskState.QUEUED, dao.runsForDefinition(standalone.definitionId).single().state)
    }

    @Test
    fun savedCalendarSurvivesResumeAndMaterializationWithoutReplayingOldDates() = runBlocking {
        val start = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        val first = Instant.parse("2026-01-03T08:00:00Z").toEpochMilli()
        val next = Instant.parse("2026-01-05T08:00:00Z").toEpochMilli()
        val calendar = AgentScheduleCalendar(explicitDates = setOf(LocalDate.parse("2026-01-03"), LocalDate.parse("2026-01-05")))
        val rule = AgentScheduleRule(AgentScheduleKind.DAILY, start, localHour = 8, localMinute = 0, calendar = calendar)
        val ids = scheduledTask("calendar", rule, start)
        val saved = requireNotNull(dao.schedule(ids.scheduleId))
        assertEquals(rule, saved.toRule())
        assertEquals(first, saved.nextRunAt)

        val repository = AgentTaskRepository(dao, clock = { next })
        assertTrue(repository.setPaused(ids.scheduleId, true))
        assertNull(dao.earliestNextRunAt())
        assertTrue(repository.setPaused(ids.scheduleId, false))
        assertEquals(next, dao.earliestNextRunAt())
        val stats = dao.materializeDueSchedules(next + 20_000, runIdFactory = { "calendar-run" }, attentionIdFactory = { "attention" })
        assertEquals(1, stats.queuedRuns)
        assertEquals(0, stats.attentionRuns)
        assertEquals(next, dao.runsForDefinition(ids.definitionId).single().scheduledFor)
        val repeated = dao.materializeDueSchedules(next + 20_000, runIdFactory = { "duplicate" }, attentionIdFactory = { "attention" })
        assertEquals(0, repeated.queuedRuns)
        assertNull(dao.earliestNextRunAt())
    }

    @Test
    fun delayedCatchUpStartsAtThePersistedArmedSlotNotAnOlderExplicitDate() = runBlocking {
        val start = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        val later = Instant.parse("2026-01-05T08:00:00Z").toEpochMilli()
        val calendar = AgentScheduleCalendar(explicitDates = setOf(LocalDate.parse("2026-01-03"), LocalDate.parse("2026-01-05")))
        val rule = AgentScheduleRule(AgentScheduleKind.DAILY, start, localHour = 8, localMinute = 0, calendar = calendar)
        val ids = scheduledTask("armed", rule, start)
        dao.setSchedulePausedRow(ids.scheduleId, paused = false, nextRunAt = later, now = later - 1)

        val stats = dao.materializeDueSchedules(later + 120_000, runIdFactory = { "armed-run" }, attentionIdFactory = { "attention" })
        assertEquals(1, stats.attentionRuns)
        assertEquals(later, dao.runsForDefinition(ids.definitionId).single().scheduledFor)
        assertNull(dao.earliestNextRunAt())
    }

    private suspend fun scheduledTask(id: String, rule: AgentScheduleRule, now: Long): AgentScheduledTaskIds {
        val ids = listOf("$id-definition", "$id-schedule").iterator()
        return AgentTaskRepository(dao, clock = { now }, idFactory = { ids.next() }).create(
            AgentTaskDraft(id, AgentTaskRunKind.CHAT, "conversation-1", "Do the task", schedule = rule, missedRunPolicy = MissedRunPolicy.ASK_USER),
        )
    }

    private suspend fun insertTask(
        id: String,
        now: Long,
        scheduledFor: Long = now,
        policy: MissedRunPolicy = MissedRunPolicy.RUN_ONCE,
    ) {
        dao.insertScheduledTask(
            definition = AgentTaskDefinitionEntity(
                id = "$id-definition",
                title = id,
                runKind = AgentTaskRunKind.CHAT,
                targetId = "conversation-1",
                promptTemplate = "Do the task",
                createdAt = now,
                updatedAt = now,
            ),
            schedule = AgentTaskScheduleEntity(
                id = "$id-schedule",
                definitionId = "$id-definition",
                kind = AgentScheduleKind.ONCE,
                startAt = scheduledFor,
                endAt = null,
                intervalMinutes = null,
                localHour = null,
                localMinute = null,
                weekdaysMask = null,
                timeZoneId = "UTC",
                missedRunPolicy = policy,
                lastScheduledFor = null,
                nextRunAt = scheduledFor,
                paused = false,
                revision = 0,
                createdAt = now,
                updatedAt = now,
            ),
        )
        if (id != "run-once" && id != "skip" && id != "ask" && id != "missed-fmt") {
            dao.insertRunIfAbsent(
                AgentTaskRunEntity(
                    id = "$id-run",
                    definitionId = "$id-definition",
                    scheduleId = "$id-schedule",
                    scheduledFor = scheduledFor,
                    attempt = 1,
                    idempotencyKey = "manual:$id",
                    state = AgentTaskState.QUEUED,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
    }
}
