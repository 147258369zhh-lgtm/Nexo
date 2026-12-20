package io.github.mangi.nexo.agent.memory

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.fork.learning.LearningDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

internal object MemoryMaintenanceScheduler {
    private const val PERIODIC_WORK_NAME = "nexo-memory-idle"
    private const val ONE_TIME_WORK_NAME = "nexo-memory-auto-drain"
    private const val MANUAL_WORK_NAME = "nexo-memory-manual"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun saveSettings(context: Context, settings: MemoryAutomationSettings) {
        MemoryAutomationSettingsStore.persist(context, settings)
        sync(context)
    }

    fun sync(context: Context) {
        val appContext = context.applicationContext
        val settings = MemoryAutomationSettingsStore.read(appContext)
        runCatching {
            val manager = WorkManager.getInstance(appContext)
            manager.cancelUniqueWork("nexo-memory-maintenance")
            manager.cancelUniqueWork("nexo-memory-maintenance-manual")

            if (!settings.extractMemory && !settings.idleEnabled) {
                manager.cancelUniqueWork(PERIODIC_WORK_NAME)
                manager.cancelUniqueWork(ONE_TIME_WORK_NAME)
                return@runCatching
            }

            if (settings.idleEnabled) {
                val intervalMinutes = settings.intervalMinutes.toLong().coerceAtLeast(15L)
                val constraints = Constraints.Builder()
                    .setRequiresCharging(settings.chargingOnly)
                    .setRequiresDeviceIdle(settings.screenOffOnly)
                    .setRequiredNetworkType(if (settings.unmeteredOnly) NetworkType.UNMETERED else NetworkType.NOT_REQUIRED)
                    .build()
                val periodic = PeriodicWorkRequestBuilder<MemoryMaintenanceWorker>(intervalMinutes, TimeUnit.MINUTES)
                    .setConstraints(constraints)
                    .build()
                manager.enqueueUniquePeriodicWork(PERIODIC_WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, periodic)
            } else {
                manager.cancelUniqueWork(PERIODIC_WORK_NAME)
            }
        }
    }

    fun enqueueManual(context: Context) {
        MemoryAutomationSettingsStore.status(context, "已触发手动整理…")
        enqueue(context, manual = true)
    }

    fun enqueue(context: Context, manual: Boolean = false) {
        val appContext = context.applicationContext
        val settings = MemoryAutomationSettingsStore.read(appContext)
        runCatching {
            val manager = WorkManager.getInstance(appContext)
            val delayMinutes = if (manual) 0L else settings.quietMinutes.toLong().coerceAtLeast(1L)
            val request = OneTimeWorkRequestBuilder<MemoryMaintenanceWorker>()
                .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
                .setInputData(workDataOf("manual" to manual))
                .build()
            if (manual) {
                manager.enqueueUniqueWork(MANUAL_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
            } else if (settings.extractMemory && settings.idleEnabled) {
                // Replace instead of KEEP so an earlier WorkManager backoff does not starve newly queued turns.
                manager.enqueueUniqueWork(ONE_TIME_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
            }
        }
    }

    fun enqueueIfPending(context: Context) {
        val appContext = context.applicationContext
        val settings = MemoryAutomationSettingsStore.read(appContext)
        if (!settings.extractMemory || !settings.idleEnabled) return
        scope.launch {
            runCatching {
                if (!AgentMemoryRepository.isEnabled()) return@launch
                if (LearningDatabase.get(appContext).memoryDao().queueSize() > 0) {
                    enqueue(appContext, manual = false)
                }
            }
        }
    }
}
