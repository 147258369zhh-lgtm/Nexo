package io.github.mangi.nexo.fork.tasks

import android.app.AlarmManager
import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.annotation.Config
import kotlinx.coroutines.runBlocking

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = TaskTestApplication::class)
class AgentTaskDeadlineWorkerTest {
    @Test fun manifestReceivesBothClockBroadcastsWithoutExportingReceiver() {
        val context = RuntimeEnvironment.getApplication()
        for (action in listOf(Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)) {
            val receiver = context.packageManager.queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0)
                .single { it.activityInfo.name == AutomationSystemReceiver::class.java.name }
            assertFalse(receiver.activityInfo.exported)
        }
    }

    @Test fun clockChangesRefreshWakeupsWithoutChangingScheduleOrQueuedExecution() = withClockChangeFixture { dao, manager ->
        val context = RuntimeEnvironment.getApplication()
        val now = System.currentTimeMillis()
        val schedule = createClockChangeSchedule(dao, now)
        val dueAt = requireNotNull(schedule.nextRunAt)
        val queuedExecution = OneTimeWorkRequestBuilder<AgentTaskWorker>()
            .setInitialDelay(1, TimeUnit.DAYS).build()
        manager.enqueueUniqueWork("clock-fixture-execution", ExistingWorkPolicy.KEEP, queuedExecution)
            .result.get(5, TimeUnit.SECONDS)

        // A timezone change restores a missing wake without changing the rule's pinned zone.
        AgentTaskWorkScheduler.rescheduleAfterClockChange(context, wallClockChanged = false)
        val before = pendingDeadline(manager)
        assertTrue(shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.any { it.triggerAtMs == dueAt })
        AgentTaskWorkScheduler.rescheduleAfterClockChange(context, wallClockChanged = false)
        assertEquals(before.id, pendingDeadline(manager).id)

        // A wall-clock change rebuilds the relative delay even when the stored epoch is unchanged.
        AgentTaskWorkScheduler.rescheduleAfterClockChange(context, wallClockChanged = true)
        assertNotEquals(before.id, pendingDeadline(manager).id)
        assertEquals(schedule, dao.schedule(schedule.id))
        assertTrue(dao.runsForDefinition(schedule.definitionId).isEmpty())
        assertEquals(WorkInfo.State.ENQUEUED, manager.getWorkInfoById(queuedExecution.id).get(5, TimeUnit.SECONDS)?.state)
    }

    @Test fun clockChangeDoesNotAdvanceRecoveryOfAnApparentlyExpiredRunningLease() = withClockChangeFixture { dao, manager ->
        val context = RuntimeEnvironment.getApplication()
        val now = System.currentTimeMillis()
        val schedule = createClockChangeSchedule(dao, now)
        AgentTaskWorkScheduler.refreshNextDeadline(context)
        val before = pendingDeadline(manager)
        ExactTaskAlarm.sync(context, null)
        val runId = requireNotNull(AgentTaskRepository(dao, clock = { now - 10_000 }).runNow(schedule.definitionId))
        val owner = "clock-fixture-owner"
        val claim = requireNotNull(dao.claimNextQueued(owner, now - 10_000, now - 1_000))
        assertEquals(runId, claim.runId)
        assertTrue(dao.markRunning(runId, owner, "clock-fixture-live", now - 9_000, now - 1_000))
        val run = requireNotNull(dao.run(runId))
        val lease = requireNotNull(dao.lease(runId))
        assertEquals(AgentTaskState.RUNNING, run.state)
        assertTrue(lease.expiresAt < now)
        val events = dao.events(runId)

        for (wallClockChanged in listOf(true, false)) {
            AgentTaskWorkScheduler.rescheduleAfterClockChange(context, wallClockChanged)
            assertEquals(before.id, pendingDeadline(manager).id)
            assertEquals(run, dao.run(runId))
            assertEquals(lease, dao.lease(runId))
            assertEquals(events, dao.events(runId))
            assertEquals(schedule, dao.schedule(schedule.id))
        }
        assertTrue(shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.any { it.triggerAtMs == schedule.nextRunAt })
    }

    private fun pendingDeadline(manager: WorkManager): WorkInfo =
        manager.getWorkInfosForUniqueWork("nexo_agent_task_next_deadline").get(5, TimeUnit.SECONDS)
            .single { it.state == WorkInfo.State.ENQUEUED }

    private suspend fun createClockChangeSchedule(dao: AgentTaskDao, now: Long): AgentTaskScheduleEntity {
        val ids = AgentTaskRepository(dao, clock = { now }).create(AgentTaskDraft(
            title = "Clock fixture", runKind = AgentTaskRunKind.CHAT, targetId = "default", promptTemplate = "Task",
            schedule = AgentScheduleRule(AgentScheduleKind.DAILY, now + TimeUnit.DAYS.toMillis(1),
                localHour = 9, localMinute = 30, timeZoneId = "Pacific/Auckland"),
            missedRunPolicy = MissedRunPolicy.RUN_ONCE,
        ))
        return requireNotNull(dao.schedule(ids.scheduleId))
    }

    private fun withClockChangeFixture(block: suspend (AgentTaskDao, WorkManager) -> Unit) = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val manager = WorkManager.getInstance(context)
        manager.cancelAllWork().result.get(5, TimeUnit.SECONDS)
        AgentTaskDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        try {
            ShadowAlarmManager.setCanScheduleExactAlarms(true)
            block(AgentTaskDatabase.get(context).agentTaskDao(), manager)
        } finally {
            ExactTaskAlarm.sync(context, null)
            ShadowAlarmManager.setCanScheduleExactAlarms(false)
            manager.cancelAllWork().result.get(5, TimeUnit.SECONDS)
            AgentTaskDatabase.closeForTests()
        }
    }

    @Test fun exactAlarmArmsOnlyWhenPermittedAndReplacesOrCancelsOnePendingWake() {
        val context = RuntimeEnvironment.getApplication()
        val shadow = shadowOf(context.getSystemService(AlarmManager::class.java))
        val whenAt = System.currentTimeMillis() + 90_000
        try {
            ShadowAlarmManager.setCanScheduleExactAlarms(false)
            ExactTaskAlarm.sync(context, whenAt)
            assertTrue(shadow.scheduledAlarms.isEmpty())
            ShadowAlarmManager.setCanScheduleExactAlarms(true)
            ExactTaskAlarm.sync(context, whenAt)
            assertEquals(whenAt, shadow.scheduledAlarms.single().triggerAtMs)
            ExactTaskAlarm.sync(context, whenAt + 60_000)
            assertEquals(whenAt + 60_000, shadow.scheduledAlarms.single().triggerAtMs)
            ExactTaskAlarm.sync(context, null)
            assertTrue(shadow.scheduledAlarms.isEmpty())
        } finally {
            ExactTaskAlarm.sync(context, null)
            ShadowAlarmManager.setCanScheduleExactAlarms(false)
        }
    }

    @Test
    @Config(application = PendingTaskTestApplication::class)
    fun readyDispatchDoesNotWaitOnCheckNowAndDeduplicatesWhilePending() {
        val context = RuntimeEnvironment.getApplication()
        val manager = WorkManager.getInstance(context)
        manager.cancelAllWork().result.get(5, TimeUnit.SECONDS)
        try {
            val slowProbe = androidx.work.OneTimeWorkRequestBuilder<AgentTaskWorker>()
                .setInitialDelay(1, TimeUnit.HOURS).build()
            manager.enqueueUniqueWork("nexo_agent_task_check_now", androidx.work.ExistingWorkPolicy.REPLACE, slowProbe)
                .result.get(5, TimeUnit.SECONDS)
            AgentTaskWorkScheduler.checkNow(context).result.get(5, TimeUnit.SECONDS)
            val chain = manager.getWorkInfosForUniqueWork("nexo_agent_task_check_now").get(5, TimeUnit.SECONDS)
            assertTrue(chain.any { it.state == WorkInfo.State.BLOCKED })

            repeat(2) { AgentTaskWorkScheduler.dispatchReady(context, "manual-fixture").result.get(5, TimeUnit.SECONDS) }
            val ready = manager.getWorkInfosForUniqueWork("nexo_agent_task_ready:manual-fixture").get(5, TimeUnit.SECONDS)
            assertTrue(ready.single().state in setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING))
            assertTrue("nexo_task_ready_dispatch" in ready.single().tags)
        } finally {
            manager.cancelAllWork().result.get(5, TimeUnit.SECONDS)
        }
    }

    @Test fun replacingDeadlineNeverCancelsAlreadyQueuedExecution() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val manager = WorkManager.getInstance(context)
        manager.cancelAllWork().result.get(5, TimeUnit.SECONDS)
        AgentTaskDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        val dao = AgentTaskDatabase.get(context).agentTaskDao()
        val definition = "deadline-definition"
        val now = System.currentTimeMillis()
        try {
            dao.insertDefinition(AgentTaskDefinitionEntity(definition, "Deadline", AgentTaskRunKind.CHAT, "default", "任务", createdAt = now, updatedAt = now))
            dao.insertRunIfAbsent(AgentTaskRunEntity("deadline-run", definition, null, now + 86_400_000L, 1,
                "deadline-manual", AgentTaskState.QUEUED, createdAt = now, updatedAt = now))
            AgentTaskWorkScheduler.refreshNextDeadline(context)
            shadowOf(Looper.getMainLooper()).idle()
            val deadline = manager.getWorkInfosForUniqueWork("nexo_agent_task_next_deadline").get(5, TimeUnit.SECONDS).last()
            assertEquals(WorkInfo.State.ENQUEUED, deadline.state)
            assertTrue(deadline.tags.contains(AgentTaskDeadlineWorker::class.java.name))
            AgentTaskWorkScheduler.checkNow(context).result.get(5, TimeUnit.SECONDS)
            val execution = manager.getWorkInfosForUniqueWork("nexo_agent_task_check_now").get(5, TimeUnit.SECONDS).last()
            assertTrue(execution.tags.contains(AgentTaskWorker::class.java.name))
            AgentTaskWorkScheduler.refreshNextDeadline(context)
            shadowOf(Looper.getMainLooper()).idle()
            val unchanged = manager.getWorkInfosForUniqueWork("nexo_agent_task_next_deadline").get(5, TimeUnit.SECONDS).last()
            assertEquals(deadline.id, unchanged.id)
            dao.insertRunIfAbsent(AgentTaskRunEntity("earlier-run", definition, null, now + 43_200_000L, 1,
                "deadline-earlier", AgentTaskState.QUEUED, createdAt = now, updatedAt = now))
            AgentTaskWorkScheduler.refreshNextDeadline(context)
            val replaced = manager.getWorkInfosForUniqueWork("nexo_agent_task_next_deadline").get(5, TimeUnit.SECONDS)
            assertTrue(replaced.any { it.id != deadline.id && it.state == WorkInfo.State.ENQUEUED })
            val old = manager.getWorkInfoById(deadline.id).get(5, TimeUnit.SECONDS)
            assertTrue(old == null || old.state == WorkInfo.State.CANCELLED)
            assertFalse(manager.getWorkInfoById(execution.id).get(5, TimeUnit.SECONDS)?.state == WorkInfo.State.CANCELLED)
        } finally {
            manager.cancelAllWork().result.get(5, TimeUnit.SECONDS)
            AgentTaskDatabase.closeForTests()
        }
    }

    @Test
    @Config(application = PendingTaskTestApplication::class)
    fun exactAlarmDispatchesExpeditedAgentTaskWorkerDirectlyWithoutDeadlineDoubleHop() {
        val context = RuntimeEnvironment.getApplication()
        val manager = WorkManager.getInstance(context)
        manager.cancelAllWork().result.get(5, TimeUnit.SECONDS)
        try {
            AgentTaskWorkScheduler.dispatchAlarm(context).result.get(5, TimeUnit.SECONDS)
            val infos = manager.getWorkInfosForUniqueWork("nexo_agent_task_alarm_dispatch").get(5, TimeUnit.SECONDS)
            val work = infos.single()
            assertTrue("Expected direct AgentTaskWorker tag, got ${work.tags}", AgentTaskWorker::class.java.name in work.tags)
            assertFalse("Must not double-hop through AgentTaskDeadlineWorker", AgentTaskDeadlineWorker::class.java.name in work.tags)
            assertTrue("nexo_task_alarm_dispatch" in work.tags)
        } finally {
            manager.cancelAllWork().result.get(5, TimeUnit.SECONDS)
        }
    }
}

class TaskTestApplication : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration get() = Configuration.Builder().build()
}

/** Keep the ready worker unsettled so the second enqueue tests KEEP, not repeat-after-completion. */
class PendingTaskTestApplication : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration get() = Configuration.Builder()
        .setWorkerFactory(object : androidx.work.WorkerFactory() {
            override fun createWorker(context: android.content.Context, workerClassName: String,
                workerParameters: androidx.work.WorkerParameters): androidx.work.ListenableWorker? {
                if (workerClassName != AgentTaskWorker::class.java.name) return null
                return object : androidx.work.CoroutineWorker(context, workerParameters) {
                    override suspend fun doWork(): Result = kotlinx.coroutines.awaitCancellation()
                }
            }
        }).build()
}
