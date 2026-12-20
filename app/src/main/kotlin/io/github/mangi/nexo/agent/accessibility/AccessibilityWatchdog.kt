package io.github.mangi.nexo.agent.accessibility

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.mangi.nexo.agent.device.RootAccess
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 轻量级无障碍保活看门狗：在开机、升级、亮屏解锁或定期 WorkManager 唤醒时检查 `:accessibility`
 * 是否被 ColorOS/系统清理，若主进程曾被杀且用户曾授权无障碍则自动触发 Root 恢复。
 */
class AccessibilityWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = context.applicationContext
        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            -> {
                AccessibilityWatchdogScheduler.ensureScheduled(app)
                RootAccessibilityRecovery.initialize(app)
                RootAccessibilityRecovery.onScreenUnlock(app)
            }
            Intent.ACTION_USER_PRESENT,
            Intent.ACTION_SCREEN_ON,
            -> {
                RootAccessibilityRecovery.onScreenUnlock(app)
            }
        }
    }
}

class AccessibilityWatchdogWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext
        runCatching {
            RootAccess.initialize(app)
            RootAccessibilityRecovery.watchdogTick(app)
        }
        Result.success()
    }
}

internal object AccessibilityWatchdogScheduler {
    const val UNIQUE_WORK_NAME = "nexo_accessibility_watchdog"
    const val INTERVAL_MINUTES = 15L

    fun ensureScheduled(context: Context) {
        runCatching {
            val request = PeriodicWorkRequestBuilder<AccessibilityWatchdogWorker>(
                INTERVAL_MINUTES,
                TimeUnit.MINUTES,
            ).build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }
}
