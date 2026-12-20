package io.github.mangi.nexo.agent.model

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Optional daily WorkManager job for eligible Magpie accounts, including both WorkBuddy regions.
 * The embedded daemon maintains a daily intent fence.
 */
internal class MagpieDailyCheckinWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        if (!MagpieDailyCheckinScheduler.isEnabled(ctx)) {
            return@withContext Result.success()
        }
        return@withContext try {
            EmbeddedMagpieDaemon.ensureRunning(ctx)
            val includeGrowth = MagpieDailyCheckinScheduler.includeGrowthTasks(ctx)
            val snap = EmbeddedMagpieDaemon.runCheckins(
                force = false,
                includeGrowthTasks = includeGrowth,
            )
            val okCount = snap.records.count { it.outcome == "claimed" }
            val alreadyCount = snap.records.count { it.outcome == "done" }
            val summary = "${snap.day} · 签到成功 $okCount / 今日已签 $alreadyCount"
            MagpieDailyCheckinScheduler.recordSummary(ctx, summary)
            try {
                UnifiedAccountQuotaRepository.refreshMagpie(force = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AndroidAgentLogger.warn("Magpie quota refresh failed: ${failure.message}")
            }
            if (shouldRetryCheckins(snap.records.map { it.outcome }, runAttemptCount)) {
                Result.retry()
            } else {
                Result.success()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            AndroidAgentLogger.warn("MagpieDailyCheckinWorker failed: ${err.message}")
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        }
    }

    private companion object {
        const val MAX_RETRIES = 3
    }
}

internal object MagpieDailyCheckinScheduler {
    private const val WORK_NAME = "nexo_magpie_daily_checkin"
    private const val PREF_NAME = "nexo_magpie_checkin_prefs"
    private const val KEY_ENABLED = "daily_auto_checkin_enabled"
    private const val KEY_INCLUDE_GROWTH = "include_growth_tasks"
    private const val KEY_LAST_SUMMARY = "last_checkin_summary"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun includeGrowthTasks(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INCLUDE_GROWTH, false)

    fun setIncludeGrowthTasks(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_INCLUDE_GROWTH, enabled).apply()
    }

    fun lastSummary(context: Context): String? =
        prefs(context).getString(KEY_LAST_SUMMARY, null)?.takeIf { it.isNotBlank() }

    fun recordSummary(context: Context, summary: String) {
        prefs(context).edit().putString(KEY_LAST_SUMMARY, summary.take(160)).apply()
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        val appCtx = context.applicationContext
        prefs(appCtx).edit().putBoolean(KEY_ENABLED, enabled).apply()
        val wm = WorkManager.getInstance(appCtx)
        if (!enabled) {
            wm.cancelUniqueWork(WORK_NAME)
            return
        }
        val initialDelayMs = computeInitialDelayMillis(ZonedDateTime.now(ZoneId.systemDefault()))
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = PeriodicWorkRequestBuilder<MagpieDailyCheckinWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
            .setConstraints(constraints)
            .build()
        wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    /** Computes delay until the next 09:05 in the supplied local time zone window. */
    internal fun computeInitialDelayMillis(nowLocal: ZonedDateTime): Long {
        var next = nowLocal.withHour(9).withMinute(5).withSecond(0).withNano(0)
        if (!next.isAfter(nowLocal)) {
            next = next.plusDays(1)
        }
        return Duration.between(nowLocal, next).toMillis().coerceAtLeast(60_000L)
    }
}

internal fun shouldRetryCheckins(outcomes: List<String>, attempt: Int): Boolean =
    attempt < 3 && outcomes.any { it == "failed" }
