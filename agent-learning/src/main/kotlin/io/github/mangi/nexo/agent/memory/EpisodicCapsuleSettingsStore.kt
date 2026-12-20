package io.github.mangi.nexo.agent.memory

import android.content.Context

object EpisodicCapsuleSettingsStore {
    private const val PREFS_NAME = "nexo_episodic_capsule"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_LAST_RUN_AT = "last_run_at"
    private const val KEY_LAST_CREATED = "last_created"

    private fun prefs(context: Context) =
        (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).commit()
    }

    fun lastRunAt(context: Context): Long = prefs(context).getLong(KEY_LAST_RUN_AT, 0L)

    fun recordRun(context: Context, nowMs: Long, createdCount: Int) {
        prefs(context).edit()
            .putLong(KEY_LAST_RUN_AT, nowMs)
            .putInt(KEY_LAST_CREATED, createdCount.coerceAtLeast(0))
            .apply()
    }

    fun resetForTests(context: Context) {
        prefs(context).edit().clear().commit()
    }
}
