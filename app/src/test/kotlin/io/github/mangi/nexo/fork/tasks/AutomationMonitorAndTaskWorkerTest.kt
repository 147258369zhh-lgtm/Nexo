package io.github.mangi.nexo.fork.tasks

import android.app.Application
import android.app.Notification
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Handler
import androidx.core.content.ContextCompat
import androidx.work.Data
import androidx.work.DefaultWorkerFactory
import androidx.work.ForegroundInfo
import androidx.work.ForegroundUpdater
import androidx.work.ProgressUpdater
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.utils.taskexecutor.TaskExecutor
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import com.google.common.util.concurrent.ListenableFuture
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AutomationMonitorAndTaskWorkerTest {
    private lateinit var context: Application

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("automation-monitor", Context.MODE_PRIVATE).edit().clear().commit()
        TestAutomationMonitorService.rejectAllForeground = false
        TestAutomationMonitorService.rejectLocationOnly = false
    }

    @After
    fun tearDown() {
        TestAutomationMonitorService.rejectAllForeground = false
        TestAutomationMonitorService.rejectLocationOnly = false
        AutomationMonitorService.running.value = false
    }

    internal class TestAutomationMonitorService : AutomationMonitorService() {
        val registeredReceiverFlags = mutableListOf<Int>()
        val promotedTypes = mutableListOf<Int>()

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int): Intent? {
            registeredReceiverFlags += flags
            return super.registerReceiver(receiver, filter, flags)
        }

        override fun registerReceiver(
            receiver: BroadcastReceiver?,
            filter: IntentFilter?,
            broadcastPermission: String?,
            scheduler: Handler?,
            flags: Int,
        ): Intent? {
            registeredReceiverFlags += flags
            return super.registerReceiver(receiver, filter, broadcastPermission, scheduler, flags)
        }

        override fun promoteForeground(notification: Notification, serviceTypes: Int) {
            promotedTypes += serviceTypes
            if (rejectAllForeground) {
                throw IllegalStateException("ForegroundServiceStartNotAllowedException")
            }
            if (rejectLocationOnly && (serviceTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) != 0) {
                throw SecurityException("Location FGS blocked in background")
            }
            super.promoteForeground(notification, serviceTypes)
        }

        companion object {
            var rejectAllForeground = false
            var rejectLocationOnly = false
        }
    }

    @Test
    fun disableQueuesStopCommand() {
        var action: String? = null
        val wrapped = object : ContextWrapper(context) {
            override fun startService(service: Intent): ComponentName {
                action = service.action
                return ComponentName(this, TestAutomationMonitorService::class.java)
            }
            override fun stopService(service: Intent): Boolean = error("Stop must be queued")
        }
        AutomationMonitorService.setEnabled(wrapped, false)
        assertEquals("stop", action)
        assertFalse(AutomationMonitorService.enabled(context))
    }

    @Test
    fun rejectedBackgroundStopFallsBackWithoutThrowing() {
        var stopped = false
        val wrapped = object : ContextWrapper(context) {
            override fun startService(service: Intent): ComponentName =
                throw IllegalStateException("background start prohibited")
            override fun stopService(service: Intent): Boolean {
                stopped = true
                return true
            }
        }
        AutomationMonitorService.setEnabled(wrapped, false)
        assertTrue(stopped)
        assertFalse(AutomationMonitorService.enabled(context))
    }

    @Test
    fun queuedStopDoesNotDisableMonitorAfterReenable() {
        context.getSharedPreferences("automation-monitor", Context.MODE_PRIVATE)
            .edit().putBoolean("enabled", true).commit()
        val controller = Robolectric.buildService(TestAutomationMonitorService::class.java).create()
        try {
            val service = controller.get()
            val stop = Intent().setAction("stop").putExtra("queued_stop", true)
            service.onStartCommand(stop, 0, 1)
            assertTrue(AutomationMonitorService.enabled(context))
            assertFalse(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun locationDenialRetriesOnlySpecialUseAndTimeoutClearsRunning() {
        shadowOf(context).grantPermissions(
            android.Manifest.permission.ACCESS_COARSE_LOCATION,
            android.Manifest.permission.ACCESS_BACKGROUND_LOCATION,
        )
        TestAutomationMonitorService.rejectLocationOnly = true
        val controller = Robolectric.buildService(TestAutomationMonitorService::class.java).create()
        val service = controller.get()
        try {
            val special = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            assertEquals(listOf(special or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, special), service.promotedTypes)
            assertTrue(AutomationMonitorService.running.value)
            assertTrue(service.registeredReceiverFlags.isNotEmpty())
            service.onTimeout(startId = 7, fgsType = special)
            assertFalse(AutomationMonitorService.running.value)
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun deniedNotificationsRollBackManualAndAutomaticEnablement() {
        shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
            .setNotificationsEnabled(false)
        val failure = runCatching { AutomationMonitorService.setEnabled(context, true) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertFalse(AutomationMonitorService.enabled(context))
        assertFalse(AutomationMonitorService.ensureEnabledForEventTriggers(context))
        assertFalse(AutomationMonitorService.enabled(context))
        assertFalse(AutomationMonitorService.running.value)
    }

    @Test
    fun disabledMonitorDoesNotResumeOnNullRestartIntent() {
        val controller = Robolectric.buildService(TestAutomationMonitorService::class.java).create()
        val service = controller.get()
        try {
            assertFalse(AutomationMonitorService.enabled(context))
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 8))
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
        }
        assertFalse(AutomationMonitorService.running.value)
    }

    @Test
    fun automationMonitorRegistersReceiverNotExportedAndReturnsNotStickyOnStop() {
        val controller = Robolectric.buildService(TestAutomationMonitorService::class.java).create()
        val service = controller.get()
        try {
            assertTrue(AutomationMonitorService.running.value)
            assertTrue(service.registeredReceiverFlags.isNotEmpty())
            service.registeredReceiverFlags.forEach { flags ->
                assertTrue(
                    "Expected RECEIVER_NOT_EXPORTED flag, got $flags",
                    (flags and ContextCompat.RECEIVER_NOT_EXPORTED) != 0,
                )
                assertEquals(0, flags and ContextCompat.RECEIVER_EXPORTED)
            }

            val stopResult = service.onStartCommand(
                Intent(context, TestAutomationMonitorService::class.java).setAction("stop"),
                0,
                3,
            )
            assertEquals(Service.START_NOT_STICKY, stopResult)
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertFalse(AutomationMonitorService.enabled(context))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun automationMonitorCatchesForegroundStartNotAllowedSafelyWithoutLeakingReceiver() {
        TestAutomationMonitorService.rejectAllForeground = true
        val controller = Robolectric.buildService(TestAutomationMonitorService::class.java).create()
        val service = controller.get()
        try {
            assertFalse(AutomationMonitorService.running.value)
            assertTrue(service.registeredReceiverFlags.isEmpty())

            val result = service.onStartCommand(Intent(context, TestAutomationMonitorService::class.java), 0, 5)
            assertEquals(Service.START_NOT_STICKY, result)
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            // onDestroy must not throw IllegalArgumentException when receiver/callback were never registered.
            controller.destroy()
        }
    }

    @Test
    fun agentTaskWorkerForegroundPromotionHandlesSuccessDenialAndCancellation() = runBlocking {
        val captured = mutableListOf<ForegroundInfo>()
        val okWorker = AgentTaskWorker(
            context,
            workerParams(
                ForegroundUpdater { _, _, info ->
                    captured += info
                    ImmediateListenableFuture<Void>(value = null)
                },
            ),
        )
        val info = okWorker.getForegroundInfo()
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, info.foregroundServiceType)
        assertTrue(okWorker.promoteForegroundSafely())
        assertEquals(1, captured.size)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, captured.single().foregroundServiceType)
        // Idempotent second call does not spam ForegroundUpdater.
        assertTrue(okWorker.promoteForegroundSafely())
        assertEquals(1, captured.size)

        // FGS start denial degrades safely to false instead of crashing background work.
        val deniedWorker = AgentTaskWorker(
            context,
            workerParams(
                ForegroundUpdater { _, _, _ ->
                    ImmediateListenableFuture<Void>(
                        failure = IllegalStateException("ForegroundServiceStartNotAllowedException"),
                    )
                },
            ),
        )
        assertFalse(deniedWorker.promoteForegroundSafely())

        // CancellationException must ALWAYS be rethrown.
        val canceledWorker = AgentTaskWorker(
            context,
            workerParams(
                ForegroundUpdater { _, _, _ ->
                    throw CancellationException("worker cancelled")
                },
            ),
        )
        val thrown = runCatching { canceledWorker.promoteForegroundSafely() }.exceptionOrNull()
        assertTrue("Expected CancellationException, got $thrown", thrown is CancellationException)
    }

    @Test
    @Config(application = PendingTaskTestApplication::class)
    fun bootRestoreFallsBackToExpeditedWorkManagerWhenNotificationsDisabled() {
        val manager = androidx.work.WorkManager.getInstance(context)
        manager.cancelAllWork().result.get(5, TimeUnit.SECONDS)
        try {
            context.getSharedPreferences("automation-monitor", Context.MODE_PRIVATE)
                .edit().putBoolean("enabled", true).commit()
            shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
                .setNotificationsEnabled(false)
            AutomationMonitorService.restoreIfEnabled(context)
            val fallback = manager.getWorkInfosForUniqueWork("nexo_agent_task_ready:boot-monitor-fallback")
                .get(5, TimeUnit.SECONDS)
            assertTrue("Expected boot fallback expedited work", fallback.isNotEmpty())
        } finally {
            manager.cancelAllWork().result.get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    @Config(application = PendingTaskTestApplication::class)
    fun foregroundHandoffReturnsBeforeRunnerAndStopCancelsWithoutReplay() = runBlocking {
        val manager = androidx.work.WorkManager.getInstance(context)
        manager.cancelAllWork().result.get(5, TimeUnit.SECONDS)
        AgentTaskDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        val dao = AgentTaskDatabase.get(context).agentTaskDao()
        val now = System.currentTimeMillis()
        val entered = CompletableDeferred<Unit>()
        val runnerExited = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val stopCallback = CompletableDeferred<() -> Unit>()
        val executions = AtomicInteger()
        val promotions = AtomicInteger()
        val exited = AtomicInteger()
        val cancellations = AtomicInteger()
        val runner = AgentTaskRunner {
            if (executions.incrementAndGet() == 2) entered.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                if (exited.incrementAndGet() == 2) runnerExited.complete(Unit)
            }
        }
        val canceller = AgentTaskRuntimeCanceller {
            if (cancellations.incrementAndGet() == 1) throw CancellationException("runtime already gone")
        }
        val worker = object : AgentTaskWorker(context, workerParams(
            ForegroundUpdater { _, _, _ ->
                promotions.incrementAndGet()
                ImmediateListenableFuture<Void>(value = null)
            },
            Data.Builder().putBoolean("ready_dispatch", true).build(),
        )) {
            override fun createTaskRunner() = runner
            override fun createCanceller() = canceller
            override suspend fun acquireExecution(id: String, onStop: () -> Unit): Boolean {
                stopCallback.complete(onStop)
                return true
            }
            override fun releaseExecution(id: String) { released.complete(Unit) }
            override fun createCoordinator(
                dao: AgentTaskDao,
                foregroundRunner: AgentTaskRunner,
                runtimeCanceller: AgentTaskRuntimeCanceller,
                maxConcurrentRuns: Int,
            ) = AgentTaskCoordinator(
                dao = dao,
                runner = foregroundRunner,
                runtimeCanceller = runtimeCanceller,
                maxConcurrentRuns = maxConcurrentRuns,
            )
        }
        val previousLimit = AgentTaskSchedulerSettings.maxConcurrentRuns(context)
        AgentTaskSchedulerSettings.setMaxConcurrentRuns(context, 2)
        try {
            val repository = AgentTaskRepository(dao)
            val draft = AgentTaskDraft(
                title = "Handoff", runKind = AgentTaskRunKind.CHAT, targetId = "default",
                promptTemplate = "Task", schedule = AgentScheduleRule(
                    AgentScheduleKind.DAILY, now + TimeUnit.DAYS.toMillis(1),
                    localHour = 9, localMinute = 30, timeZoneId = "UTC",
                ), missedRunPolicy = MissedRunPolicy.RUN_ONCE, paused = true,
            )
            val runs = List(2) { index ->
                val ids = repository.create(draft.copy(title = "Handoff $index"))
                requireNotNull(repository.runNow(ids.definitionId))
            }
            val result = withTimeout(5_000) { worker.doWork() }
            assertEquals(androidx.work.ListenableWorker.Result.success(), result)
            withTimeout(5_000) { entered.await() }
            assertEquals(1, promotions.get())
            assertEquals(2, executions.get())
            assertFalse(runnerExited.isCompleted)
            runs.forEach { assertEquals(AgentTaskState.RUNNING, dao.run(it)?.state) }

            withTimeout(5_000) {
                withContext(Dispatchers.IO) { stopCallback.await().invoke() }
                runnerExited.await()
                released.await()
            }
            assertEquals(2, cancellations.get())
            runs.forEach {
                assertEquals(AgentTaskState.CANCELED, dao.run(it)?.state)
                assertEquals(null, dao.lease(it))
            }
            withTimeout(5_000) { AgentTaskCoordinator(dao, runner).tick() }
            assertEquals(2, executions.get())
            runs.forEach { assertEquals(AgentTaskState.CANCELED, dao.run(it)?.state) }
        } finally {
            AgentTaskSchedulerSettings.setMaxConcurrentRuns(context, previousLimit)
            if (stopCallback.isCompleted && !released.isCompleted) {
                withTimeout(5_000) {
                    withContext(Dispatchers.IO) { stopCallback.await().invoke() }
                    released.await()
                }
            }
            manager.cancelAllWork().result.get(5, TimeUnit.SECONDS)
            AgentTaskDatabase.closeForTests()
        }
    }

    private class ImmediateListenableFuture<V>(
        private val value: V? = null,
        private val failure: Throwable? = null,
    ) : ListenableFuture<V> {
        override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
        override fun isCancelled(): Boolean = false
        override fun isDone(): Boolean = true
        override fun get(): V =
            if (failure != null) throw ExecutionException(failure)
            else @Suppress("UNCHECKED_CAST") (value as V)
        override fun get(timeout: Long, unit: TimeUnit): V = get()
        override fun addListener(listener: Runnable, executor: Executor) = executor.execute(listener)
    }

    private fun workerParams(foregroundUpdater: ForegroundUpdater, input: Data = Data.EMPTY): WorkerParameters {
        val executor = Executor { it.run() }
        val taskExecutor = WorkManagerTaskExecutor(executor)
        val factory: WorkerFactory = DefaultWorkerFactory
        val progressUpdater = ProgressUpdater { _, _, _ -> ImmediateListenableFuture<Void>(value = null) }
        val ctor = WorkerParameters::class.java.declaredConstructors.first().apply { isAccessible = true }
        val args = ctor.parameterTypes.map { type ->
            when (type) {
                UUID::class.java -> UUID.randomUUID()
                Data::class.java -> input
                Collection::class.java -> emptyList<String>()
                WorkerParameters.RuntimeExtras::class.java -> WorkerParameters.RuntimeExtras()
                Int::class.javaPrimitiveType, Int::class.java -> 0
                Executor::class.java -> executor
                CoroutineContext::class.java -> Dispatchers.Default
                TaskExecutor::class.java -> taskExecutor
                WorkerFactory::class.java -> factory
                ProgressUpdater::class.java -> progressUpdater
                ForegroundUpdater::class.java -> foregroundUpdater
                else -> error("Unexpected WorkerParameters constructor param: $type")
            }
        }.toTypedArray()
        return ctor.newInstance(*args) as WorkerParameters
    }
}
