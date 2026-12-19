package io.github.mangi.nexo.fork.tasks

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.mangi.nexo.agent.memory.MemoryAutomationCapture
import io.github.mangi.nexo.agent.runtime.LocalInferenceScheduling
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntime
import io.github.mangi.nexo.agent.workflow.NotebookRecording
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Periodic WorkManager worker for T-minus proactive context scanning, Morning/Evening Digest
 * compilation, and offline routine inference. Respects [AttentionGovernanceEngine] and
 * [io.github.mangi.nexo.agent.memory.MaintenanceEligibility]-style device resource guards.
 */
internal class ProactiveDigestWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        val manual = inputData.getBoolean(KEY_MANUAL, false)
        val now = System.currentTimeMillis()
        val prefs = AttentionGovernancePrefs(ctx)

        // Decoupled from Muse: Plugin 2.0 Live Space watchers ALWAYS run regardless of whether
        // Proactive Assistant (Muse) is enabled or disabled.
        runPlugin2WatchersSafely(ctx, force = manual)

        currentCoroutineContext().ensureActive()
        val governance = AttentionGovernanceEngine(ctx)
        val settings = governance.settings()
        if (!settings.enabled && !manual) {
            prefs.recordLastRunHealth(STATUS_DISABLED, "主动助手已关闭（插件实时监控照常运行）", now)
            return@withContext Result.success()
        }

        if (!manual) {
            val skipReason = ineligibilityReason(ctx)
            if (skipReason != null) {
                prefs.recordLastRunHealth(STATUS_DEFERRED, skipReason, now)
                AndroidAgentLogger.info("Proactive digest worker deferred: $skipReason (attempt=$runAttemptCount)")
                return@withContext if (runAttemptCount < MAX_TRANSIENT_RETRIES) Result.retry() else Result.success()
            }
        }

        try {
            val repo = ProactiveProposalRepository(ctx, governance = governance)
            repo.pruneExpired()

            val watcher = ProactiveContextWatcher(
                repository = repo,
                dataSource = DefaultProactiveContextDataSource(ctx),
                topicBriefingProvider = WebDigestTopicBriefingProvider(ctx),
                digestDelivery = DefaultProactiveDigestDelivery(ctx, automatic = !manual),
            )
            val emitters = ProactiveEngagementEmitters(
                ctx,
                repository = repo,
                dataSource = DefaultProactiveEngagementDataSource(ctx),
            )
            val emittedCount = ProactiveDigestScan.run(
                watcher, emitters, governance, settings, prefs, now, manual,
            ) { at -> ProactiveRoutineInference.analyzeAndSubmitIfDue(ctx, nowMs = at).size }
            currentCoroutineContext().ensureActive()
            val summary = if (emittedCount > 0) "已更新感知 · 新增 $emittedCount 条建议" else "感知正常 · 暂无新建议"
            prefs.recordLastRunHealth(STATUS_OK, summary, now)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AndroidAgentLogger.warn("Proactive digest worker failed: type=${failure.safeLogType()}")
            prefs.recordLastRunHealth(STATUS_FAILED, "扫描异常（${failure.safeLogType()}），将自动重试", now)
            if (runAttemptCount < MAX_TRANSIENT_RETRIES) Result.retry() else Result.success()
        }
    }

    private suspend fun runPlugin2WatchersSafely(ctx: Context, force: Boolean) {
        try {
            val testRunner = plugin2WatcherRunnerForTests
            if (testRunner != null) {
                testRunner(ctx, force)
            } else {
                io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager.get(ctx)
                    .watcherEngine
                    .runDueWatchers(force = force)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            AndroidAgentLogger.warn("Plugin2 live watchers skipped: type=${err.safeLogType()}")
        }
    }

    companion object {
        const val KEY_MANUAL = "manual"
        const val STATUS_OK = "OK"
        const val STATUS_DEFERRED = "DEFERRED"
        const val STATUS_DISABLED = "DISABLED"
        const val STATUS_FAILED = "FAILED"
        private const val MAX_TRANSIENT_RETRIES = 3

        @Volatile
        internal var plugin2WatcherRunnerForTests: (suspend (Context, Boolean) -> Unit)? = null

        @Volatile
        internal var deviceEligibilityReasonForTests: ((Context) -> String?)? = null

        internal fun ineligibilityReason(context: Context): String? {
            deviceEligibilityReasonForTests?.let { return it(context) }
            if (MemoryAutomationCapture.activeRuns.get() > 0) return "记忆整理中，已延后重试"
            if (NotebookRecording.state.value.active || LocalSpeechRuntime.hasActiveAudio()) return "语音/录音进行中，已延后重试"
            if (LocalInferenceScheduling.foregroundBusy()) return "本地推理繁忙，已延后重试"
            val power = runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull()
            if ((power?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_SEVERE) return "设备温度偏高，已延后"
            if (power?.isPowerSaveMode == true) return "省电模式开启，已延后"
            val mem = ActivityManager.MemoryInfo()
            runCatching { context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(mem) }
            if (mem.lowMemory) return "可用内存偏低，已延后"
            return null
        }

        internal fun isDeviceEligible(context: Context): Boolean = ineligibilityReason(context) == null

        internal fun resolveDueDigestPeriod(
            settings: ProactiveGovernanceSettings,
            minuteOfDay: Int,
            dayIso: String,
            lastMorningDay: String?,
            lastEveningDay: String?,
            manual: Boolean = false,
        ): ProactiveDigestPeriod? = ProactiveDigestScan.resolveDueDigestPeriod(
            settings, minuteOfDay, dayIso, lastMorningDay, lastEveningDay, manual,
        )

        internal fun isWithinDigestWindow(minuteOfDay: Int, targetMinute: Int) =
            ProactiveDigestScan.isWithinDigestWindow(minuteOfDay, targetMinute)
    }
}

internal object ProactiveDigestScheduler {
    const val ACTION_DIGEST_ALARM = "io.github.zhh_lgtm.nexo.action.PROACTIVE_DIGEST_ALARM"
    private const val DIGEST_ALARM_REQUEST_CODE = 49_211
    private const val PERIODIC_WORK_NAME = "nexo_proactive_digest_watch"
    private const val IMMEDIATE_WORK_NAME = "nexo_proactive_digest_immediate"
    private const val PERIODIC_INTERVAL_MINUTES = 30L

    fun sync(context: Context) {
        val appContext = context.applicationContext ?: context
        // Always keep the periodic worker scheduled so Plugin 2.0 Live Space watchers continue
        // ticking independently even when Proactive Assistant (Muse) is toggled off.
        runCatching {
            val wm = WorkManager.getInstance(appContext)
            val request = PeriodicWorkRequestBuilder<ProactiveDigestWorker>(
                PERIODIC_INTERVAL_MINUTES,
                TimeUnit.MINUTES,
            )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
                .build()
            wm.enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }.onFailure { err ->
            AndroidAgentLogger.warn("Proactive digest schedule sync failed: type=${err.safeLogType()}")
        }
        syncNextDigestAlarm(appContext)
    }

    internal fun nextDigestTriggerEpochMs(
        settings: ProactiveGovernanceSettings,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long? = ProactiveDigestScan.nextDigestTriggerEpochMs(settings, nowMs, zone)

    private fun syncNextDigestAlarm(appContext: Context) {
        runCatching {
            val alarm = appContext.getSystemService(AlarmManager::class.java) ?: return
            val intent = Intent(appContext, AutomationSystemReceiver::class.java).setAction(ACTION_DIGEST_ALARM)
            val settings = AttentionGovernancePrefs(appContext).readSettings()
            val nextAt = nextDigestTriggerEpochMs(settings)
            if (nextAt == null) {
                PendingIntent.getBroadcast(
                    appContext,
                    DIGEST_ALARM_REQUEST_CODE,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
                )?.let { existing ->
                    alarm.cancel(existing)
                    existing.cancel()
                }
                return
            }
            val pending = PendingIntent.getBroadcast(
                appContext,
                DIGEST_ALARM_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            if (alarm.canScheduleExactAlarms()) {
                alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextAt, pending)
            } else {
                alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextAt, pending)
            }
        }.onFailure { err ->
            AndroidAgentLogger.warn("Proactive digest alarm sync skipped: type=${err.safeLogType()}")
        }
    }

    fun triggerImmediateScan(context: Context, manual: Boolean = true) {
        val appContext = context.applicationContext ?: context
        runCatching {
            val data = androidx.work.workDataOf(ProactiveDigestWorker.KEY_MANUAL to manual)
            val request = OneTimeWorkRequestBuilder<ProactiveDigestWorker>()
                .setInputData(data)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(appContext)
                .enqueueUniqueWork(IMMEDIATE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
