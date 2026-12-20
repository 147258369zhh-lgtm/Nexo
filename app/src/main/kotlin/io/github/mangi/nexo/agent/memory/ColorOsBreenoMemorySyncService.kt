package io.github.mangi.nexo.agent.memory

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.tool.AgentColorOsMemoryTools
import io.github.mangi.nexo.config.HookPreferences
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.NexoBackupBusyException
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.kernel.api.BreenoSyncPolicy
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId
import java.util.concurrent.TimeUnit

/**
 * Isolated ColorOS Breeno Memory incremental sync module.
 *
 * - Default 3-day periodic WorkManager cadence (`BreenoSyncPolicy.DEFAULT_INTERVAL_DAYS = 3`),
 *   ZERO disk polling.
 * - Strictly watermarked pagination (`COALESCE(update_time, created_time)` + `memory_id`),
 *   dedup via `sourceRef = "coloros:breeno:<memory_id>"`, sensitive-data filtering,
 *   and Layer 2 Conflict Inbox routing on conflicting facts.
 * - Clean no-op when Stage 4 hook `HookModuleId.COLOROS_BREENO_MEMORY_SYNC` is disabled.
 */
internal class ColorOsBreenoMemorySyncService(
    context: Context,
    database: LearningDatabase = LearningDatabase.get(context),
    source: BreenoIncrementalSource = defaultSource(context),
    isHookEnabled: () -> Boolean = { defaultHookEnabled(context) },
    isMemoryEnabled: suspend () -> Boolean = { defaultMemoryEnabled() },
    clock: () -> Long = System::currentTimeMillis,
) : BreenoSyncEngine(
    appContext = context.applicationContext,
    repository = MemoryReviewRepository(database, clock),
    source = source,
    isHookEnabled = isHookEnabled,
    isMemoryEnabled = isMemoryEnabled,
    clock = clock,
    store = Store,
    schedule = ColorOsBreenoMemorySyncScheduler::sync,
    exclusive = { block -> NexoBackupOperations.exclusive(block = block) },
    isBackupBusy = { it is NexoBackupBusyException },
) {
    companion object {
        internal val Store = BreenoSyncPreferences()
        private const val ENHANCEMENT_HISTORY_PREFS = "nexo_enhancement_ui_history"

        internal fun defaultHookEnabled(context: Context): Boolean {
            val appContext = context.applicationContext
            val livePrefs = NexoApp.settingsPreferences.value
                ?: HookPreferences.remotePreferencesForUi(NexoApp.serviceInstance)
            if (livePrefs != null) {
                val enabled = Prefs.isHookModuleEnabled(livePrefs, HookModuleId.COLOROS_BREENO_MEMORY_SYNC)
                Store.saveCachedHookEnabled(appContext, enabled)
                return enabled
            }
            Store.readCachedHookEnabled(appContext)?.let { return it }
            val key = HookModuleId.COLOROS_BREENO_MEMORY_SYNC.enabledPrefKey
            val historyPrefs = runCatching {
                appContext.getSharedPreferences(ENHANCEMENT_HISTORY_PREFS, Context.MODE_PRIVATE)
            }.getOrNull()
            if (historyPrefs != null && historyPrefs.contains(key)) {
                return historyPrefs.getBoolean(key, HookModuleId.COLOROS_BREENO_MEMORY_SYNC.defaultEnabled)
            }
            val localPrefs = Prefs.localAgentPreferences()
            if (localPrefs != null && localPrefs.contains(key)) {
                return localPrefs.getBoolean(key, HookModuleId.COLOROS_BREENO_MEMORY_SYNC.defaultEnabled)
            }
            return HookModuleId.COLOROS_BREENO_MEMORY_SYNC.defaultEnabled
        }

        internal suspend fun defaultMemoryEnabled(): Boolean =
            AgentMemoryRepository.isEnabled()

        private fun defaultSource(context: Context): BreenoIncrementalSource =
            BreenoIncrementalSource { sinceMs, lastMemoryId, limit ->
                BoundedRootCommandExecutor(AndroidAgentLogger).use { root ->
                    AgentColorOsMemoryTools(context.applicationContext, root)
                        .syncIncremental(sinceMs = sinceMs, lastMemoryId = lastMemoryId, limit = limit)
                        .content
                }
            }
    }
}

internal object ColorOsBreenoMemorySyncScheduler {
    const val PERIODIC_WORK_NAME: String = "nexo-coloros-breeno-sync-periodic"
    const val MANUAL_WORK_NAME: String = "nexo-coloros-breeno-sync-manual"

    fun sync(context: Context, policy: BreenoSyncPolicy = ColorOsBreenoMemorySyncService.Store.readPolicy(context)) {
        val appContext = context.applicationContext
        val normalized = policy.normalized()
        runCatching {
            val manager = WorkManager.getInstance(appContext)
            if (!normalized.enabled) {
                manager.cancelUniqueWork(PERIODIC_WORK_NAME)
                return@runCatching
            }
            val constraints = Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .build()
            val periodic = PeriodicWorkRequestBuilder<ColorOsBreenoMemorySyncWorker>(
                normalized.intervalDays.toLong(),
                TimeUnit.DAYS,
            )
                .setConstraints(constraints)
                .setInputData(workDataOf(ColorOsBreenoMemorySyncWorker.KEY_MANUAL to false))
                .build()
            manager.enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                periodic,
            )
        }
    }

    fun enqueueManualSync(context: Context) {
        val appContext = context.applicationContext
        runCatching {
            val request = OneTimeWorkRequestBuilder<ColorOsBreenoMemorySyncWorker>()
                .setInputData(workDataOf(ColorOsBreenoMemorySyncWorker.KEY_MANUAL to true))
                .build()
            WorkManager.getInstance(appContext).enqueueUniqueWork(
                MANUAL_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }
    }
}
