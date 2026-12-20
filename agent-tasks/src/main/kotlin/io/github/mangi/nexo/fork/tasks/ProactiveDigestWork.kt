package io.github.mangi.nexo.fork.tasks

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.core.safeLogType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Runs live watchers independently of the assistant preference, then scans eligible sources. */
abstract class ProactiveDigestWork(
    appContext: Context,
    workerParams: WorkerParameters,
    private val logger: AgentLogger,
    private val repository: (Context, AttentionGovernanceEngine) -> ProactiveDecisions,
    private val dataSource: (Context) -> ProactiveContextDataSource,
    private val topics: (Context) -> DigestTopicBriefingProvider,
    private val delivery: (Context, Boolean) -> ProactiveDigestDelivery,
    private val engagement: (Context) -> ProactiveEngagementDataSource,
    private val scanRoutines: suspend (Context, Long) -> Int,
) : CoroutineWorker(appContext, workerParams) {
    protected abstract suspend fun runWatchers(ctx: Context, force: Boolean)
    protected abstract fun ineligibilityReason(context: Context): String?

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
                logger.info("Proactive digest worker deferred: $skipReason (attempt=$runAttemptCount)")
                return@withContext if (runAttemptCount < MAX_TRANSIENT_RETRIES) Result.retry() else Result.success()
            }
        }

        try {
            val repo = repository(ctx, governance)
            repo.pruneExpired()

            val watcher = ProactiveContextWatcher(
                repository = repo,
                dataSource = dataSource(ctx),
                topicBriefingProvider = topics(ctx),
                digestDelivery = delivery(ctx, !manual),
            )
            val emitters = ProactiveEngagementEmitters(
                ctx,
                repository = repo,
                dataSource = engagement(ctx),
            )
            val emittedCount = ProactiveDigestScan.run(
                watcher, emitters, governance, settings, prefs, now, manual,
            ) { at -> scanRoutines(ctx, at) }
            currentCoroutineContext().ensureActive()
            val summary = if (emittedCount > 0) "已更新感知 · 新增 $emittedCount 条建议" else "感知正常 · 暂无新建议"
            prefs.recordLastRunHealth(STATUS_OK, summary, now)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn("Proactive digest worker failed: type=${failure.safeLogType()}")
            prefs.recordLastRunHealth(STATUS_FAILED, "扫描异常（${failure.safeLogType()}），将自动重试", now)
            if (runAttemptCount < MAX_TRANSIENT_RETRIES) Result.retry() else Result.success()
        }
    }

    private suspend fun runPlugin2WatchersSafely(ctx: Context, force: Boolean) {
        try {
            runWatchers(ctx, force)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            logger.warn("Plugin2 live watchers skipped: type=${err.safeLogType()}")
        }
    }

    companion object {
        internal const val KEY_MANUAL = "manual"
        private const val STATUS_OK = "OK"
        const val STATUS_DEFERRED = "DEFERRED"
        const val STATUS_DISABLED = "DISABLED"
        const val STATUS_FAILED = "FAILED"
        private const val MAX_TRANSIENT_RETRIES = 3
    }
}

class DigestDeviceEligibility(
    private val memoryBusy: () -> Boolean,
    private val recording: () -> Boolean,
    private val audioActive: () -> Boolean,
    private val inferenceBusy: () -> Boolean,
) {
    fun ineligibilityReason(context: Context): String? {
        if (memoryBusy()) return "记忆整理中，已延后重试"
        if (recording() || audioActive()) return "语音/录音进行中，已延后重试"
        if (inferenceBusy()) return "本地推理繁忙，已延后重试"
        val power = runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull()
        if ((power?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_SEVERE) return "设备温度偏高，已延后"
        if (power?.isPowerSaveMode == true) return "省电模式开启，已延后"
        val mem = ActivityManager.MemoryInfo()
        runCatching { context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(mem) }
        if (mem.lowMemory) return "可用内存偏低，已延后"
        return null
    }
}
