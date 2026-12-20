package io.github.mangi.nexo.agent.memory

import android.content.Context
import android.content.SharedPreferences
import io.github.zhh_lgtm.nexo.kernel.api.BreenoSyncCursor
import io.github.zhh_lgtm.nexo.kernel.api.BreenoSyncPolicy

/** Cursor, policy and status share the existing ColorOS sync preference file. */
class BreenoSyncPreferences {
    private companion object {
        private const val PREFS_NAME = "nexo_coloros_breeno_sync"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_INTERVAL_DAYS = "interval_days"
        private const val KEY_BATCH_SIZE = "batch_size"
        private const val KEY_MAX_PAGES = "max_pages"
        private const val KEY_CURSOR_TIME = "cursor_updated_ms"
        private const val KEY_CURSOR_ID = "cursor_memory_id"
        private const val KEY_TOTAL_SYNCED = "total_synced"
        private const val KEY_LAST_SYNC_AT = "last_sync_at"
        private const val KEY_LAST_STATUS = "last_status"
        private const val KEY_LAST_ERROR = "last_error"
        private const val KEY_CACHED_HOOK_ENABLED = "cached_hook_enabled"
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun readPolicy(context: Context): BreenoSyncPolicy = prefs(context).let { p ->
        BreenoSyncPolicy(
            enabled = p.getBoolean(KEY_ENABLED, true),
            intervalDays = p.getInt(KEY_INTERVAL_DAYS, BreenoSyncPolicy.DEFAULT_INTERVAL_DAYS),
            batchSize = p.getInt(KEY_BATCH_SIZE, BreenoSyncPolicy.DEFAULT_BATCH_SIZE),
            maxPagesPerRun = p.getInt(KEY_MAX_PAGES, BreenoSyncPolicy.DEFAULT_MAX_PAGES),
        ).normalized()
    }

    fun savePolicy(context: Context, policy: BreenoSyncPolicy) {
        val normalized = policy.normalized()
        prefs(context).edit()
            .putBoolean(KEY_ENABLED, normalized.enabled)
            .putInt(KEY_INTERVAL_DAYS, normalized.intervalDays)
            .putInt(KEY_BATCH_SIZE, normalized.batchSize)
            .putInt(KEY_MAX_PAGES, normalized.maxPagesPerRun)
            .commit()
    }

    fun readCursor(context: Context): BreenoSyncCursor = prefs(context).let { p ->
        BreenoSyncCursor(
            lastUpdatedTimeMs = p.getLong(KEY_CURSOR_TIME, 0L).coerceAtLeast(0L),
            lastMemoryId = p.getString(KEY_CURSOR_ID, "").orEmpty(),
            totalSyncedCount = p.getLong(KEY_TOTAL_SYNCED, 0L).coerceAtLeast(0L),
            lastSyncAtMs = p.getLong(KEY_LAST_SYNC_AT, 0L).coerceAtLeast(0L),
        )
    }

    fun saveCursor(context: Context, cursor: BreenoSyncCursor) {
        prefs(context).edit()
            .putLong(KEY_CURSOR_TIME, cursor.lastUpdatedTimeMs)
            .putString(KEY_CURSOR_ID, cursor.lastMemoryId)
            .putLong(KEY_TOTAL_SYNCED, cursor.totalSyncedCount)
            .putLong(KEY_LAST_SYNC_AT, cursor.lastSyncAtMs)
            .commit()
    }

    fun recordStatus(context: Context, status: String, error: String) {
        prefs(context).edit()
            .putString(KEY_LAST_STATUS, status.take(200))
            .putString(KEY_LAST_ERROR, error.take(120))
            .commit()
    }

    fun lastStatus(context: Context): String = prefs(context).getString(KEY_LAST_STATUS, "尚未同步").orEmpty()
    fun lastError(context: Context): String = prefs(context).getString(KEY_LAST_ERROR, "").orEmpty()

    fun saveCachedHookEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CACHED_HOOK_ENABLED, enabled).commit()
    }

    fun readCachedHookEnabled(context: Context): Boolean? {
        val p = prefs(context)
        return if (p.contains(KEY_CACHED_HOOK_ENABLED)) p.getBoolean(KEY_CACHED_HOOK_ENABLED, true) else null
    }

    fun resetForTests(context: Context) {
        prefs(context).edit().clear().commit()
    }
}
