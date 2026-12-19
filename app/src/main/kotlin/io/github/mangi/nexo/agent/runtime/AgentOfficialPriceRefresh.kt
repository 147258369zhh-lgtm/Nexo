package io.github.mangi.nexo.agent.runtime

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal object AgentOfficialPriceRefresh {
    private const val WORK_NAME = "nexo-official-price-refresh"
    private const val PREFERENCES = "official_price_refresh"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_STATUS = "status"
    private const val KEY_CHECKED_AT = "checked_at"
    fun enabled(context: Context) = context.applicationContext
        .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        check(preferences(context).edit().putBoolean(KEY_ENABLED, enabled).commit()) {
            "PRICE_REFRESH_SETTING_UNAVAILABLE"
        }
        if (enabled) schedule(context) else WorkManager.getInstance(context.applicationContext)
            .cancelUniqueWork(WORK_NAME)
    }

    fun status(context: Context): String? = preferences(context).getString(KEY_STATUS, null)

    fun checkedAt(context: Context): Long = preferences(context).getLong(KEY_CHECKED_AT, 0)

    fun schedule(context: Context) {
        if (!enabled(context)) return
        val request = PeriodicWorkRequestBuilder<AgentOfficialPriceRefreshWorker>(7, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    internal fun recordStatus(context: Context, message: String, checkedAt: Long = System.currentTimeMillis()) {
        check(preferences(context).edit().putString(KEY_STATUS, message.take(300))
            .putLong(KEY_CHECKED_AT, checkedAt).commit()) { "PRICE_REFRESH_STATUS_UNAVAILABLE" }
    }

    private fun preferences(context: Context) = context.applicationContext
        .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
}

internal class AgentOfficialPriceRefreshWorker(
    context: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!AgentOfficialPriceRefresh.enabled(applicationContext)) return@withContext Result.success()
        AgentOfficialPriceRefresh.recordStatus(applicationContext, "正在检查官方价格")
        val openAi = runCatching {
            val entries = OfficialPricePages.fetchOpenAiPrices()
            AgentTokenPriceStore.applyOfficialPrices(applicationContext, entries)
            entries.first().verifiedOn
        }.onFailure { failure ->
            if (failure is CancellationException || failure is RunStopSignal || failure is Error) throw failure
        }
        currentCoroutineContext().ensureActive()
        val deepSeek = runCatching {
            val schedule = OfficialPricePages.fetchDeepSeekPrices()
            AgentDeepSeekPriceSchedule.save(applicationContext, schedule)
            schedule.verifiedOn
        }.onFailure { failure ->
            if (failure is CancellationException || failure is RunStopSignal || failure is Error) throw failure
        }
        currentCoroutineContext().ensureActive()
        if (openAi.isSuccess || deepSeek.isSuccess) {
            val checked = listOfNotNull(openAi.getOrNull(), deepSeek.getOrNull()).maxOrNull()
            AgentOfficialPriceRefresh.recordStatus(applicationContext, "官方价格已检查 " + checked)
            Result.success()
        } else {
            val message = listOfNotNull(openAi.exceptionOrNull(), deepSeek.exceptionOrNull())
                .firstOrNull()?.message?.take(100) ?: "网络或页面结构异常"
            AgentOfficialPriceRefresh.recordStatus(
                applicationContext,
                "官方价格检查失败，已保留现有价格：" + message,
            )
            if (runAttemptCount < 2) Result.retry() else Result.success()
        }
    }
}
