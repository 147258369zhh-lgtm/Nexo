package io.github.mangi.nexo.agent.accessibility

import android.content.Context
import android.provider.Settings
import java.io.File

private const val PREFS = "nexo_root_accessibility_recovery"
private const val ENABLED = "enabled"
private const val PENDING = "pending_rebind"
private const val USER_AUTHORIZED = "user_authorized_accessibility"
private const val USER_AUTHORIZED_FILE = "nexo_accessibility_user_authorized.flag"

internal class AccessibilityRecoveryStorage {
    private var recoveryBudget: AccessibilityRecoveryBudget? = null

    fun enabled(context: Context): Boolean? {
        val prefs = preferences(context)
        return if (prefs.contains(ENABLED)) prefs.getBoolean(ENABLED, false) else null
    }

    fun setEnabled(context: Context, enabled: Boolean) =
        preferences(context).edit().putBoolean(ENABLED, enabled).commit()

    fun clearPending(context: Context) {
        preferences(context).edit().putBoolean(PENDING, false).apply()
    }

    /** 记录用户至少成功连接过一次无障碍服务（同时落盘跨进程标记文件与 Prefs）。 */
    fun markUserAuthorized(context: Context) {
        val app = context.applicationContext
        runCatching { preferences(app).edit().putBoolean(USER_AUTHORIZED, true).apply() }
        runCatching {
            val marker = userAuthorizedMarkerFile(app)
            if (!marker.exists()) marker.writeText("1")
        }
    }

    fun isUserAuthorized(context: Context): Boolean {
        val app = context.applicationContext
        if (preferences(app).getBoolean(USER_AUTHORIZED, false)) return true
        return runCatching { userAuthorizedMarkerFile(app).exists() }.getOrDefault(false)
    }

    fun savePending(context: Context, value: Boolean): Boolean {
        // Root 修改前必须确认 journal 落盘；完成时也必须确认清除成功，不能异步 apply。
        val prefs = preferences(context)
        val saved = prefs.edit().putBoolean(PENDING, value).commit()
        // commit 失败仍会更新内存；保持阻断标记，不能让下次恢复把失败误认为已清理。
        if (!saved && !value) prefs.edit().putBoolean(PENDING, true).apply()
        return saved
    }

    @Synchronized
    fun budget(context: Context): AccessibilityRecoveryBudget {
        recoveryBudget?.let { return it }
        return AccessibilityRecoveryBudget(PrefsAccessibilityRecoveryBudgetStore(preferences(context)))
            .also { recoveryBudget = it }
    }

    /** Settings.Global boot_count identifies a boot; unavailable identity forces conservative backoff. */
    fun bootCount(context: Context): Int? = runCatching {
        Settings.Global.getInt(context.contentResolver, "boot_count").takeIf { it >= 0 }
    }.getOrNull()

    private fun userAuthorizedMarkerFile(context: Context): File = File(context.applicationContext.filesDir, USER_AUTHORIZED_FILE)
    fun pending(context: Context) = preferences(context).getBoolean(PENDING, false)
    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

internal class PrefsAccessibilityRecoveryBudgetStore(
    private val preferences: android.content.SharedPreferences,
) : AccessibilityRecoveryBudgetStore {
    override fun load(): AccessibilityRecoveryBudgetRecord {
        val values = runCatching { preferences.all }.getOrDefault(emptyMap())
        val attemptsValue = values[MapAccessibilityRecoveryBudgetStore.KEY_ATTEMPTS]
        val timestampValue = values[MapAccessibilityRecoveryBudgetStore.KEY_ATTEMPT_AT_EPOCH_MS]
        val bootValue = values[MapAccessibilityRecoveryBudgetStore.KEY_ATTEMPT_BOOT_COUNT]
        val maxTier = AccessibilityRecoveryBudget.MAX_ATTEMPT_TIER
        // A malformed record must never reopen an automatic Root recovery budget immediately.
        val attempts = (attemptsValue as? Number)?.toLong()?.let { stored ->
            if (stored !in 0L..maxTier.toLong()) maxTier else stored.toInt()
        } ?: if (attemptsValue == null && timestampValue == null && bootValue == null) 0 else maxTier
        val timestamp = (timestampValue as? Number)?.toLong()
        val boot = (bootValue as? Number)?.toInt()?.takeIf { it >= 0 }
        val malformedAttempt = attempts > 0 && (timestamp == null || timestamp <= 0L || boot == null)
        return AccessibilityRecoveryBudgetRecord(
            attempts = if (malformedAttempt) maxTier else attempts,
            lastAttemptAtEpochMs = timestamp,
            lastAttemptBootCount = boot,
        )
    }

    override fun save(record: AccessibilityRecoveryBudgetRecord): Boolean =
        runCatching {
            preferences.edit()
                .putInt(MapAccessibilityRecoveryBudgetStore.KEY_ATTEMPTS, record.attempts)
                .apply {
                    record.lastAttemptAtEpochMs?.let { putLong(MapAccessibilityRecoveryBudgetStore.KEY_ATTEMPT_AT_EPOCH_MS, it) }
                        ?: remove(MapAccessibilityRecoveryBudgetStore.KEY_ATTEMPT_AT_EPOCH_MS)
                    record.lastAttemptBootCount?.let { putInt(MapAccessibilityRecoveryBudgetStore.KEY_ATTEMPT_BOOT_COUNT, it) }
                        ?: remove(MapAccessibilityRecoveryBudgetStore.KEY_ATTEMPT_BOOT_COUNT)
                }
                .commit()
        }.getOrDefault(false)
}
