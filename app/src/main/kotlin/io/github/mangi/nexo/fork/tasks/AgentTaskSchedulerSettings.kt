package io.github.mangi.nexo.fork.tasks

import android.content.Context
import io.github.mangi.nexo.data.repository.AgentRuntimeLimitsStore

/** Persisted admission limit for durable task execution. */
internal object AgentTaskSchedulerSettings {
    const val DEFAULT_MAX_CONCURRENT_RUNS = DEFAULT_TASK_CONCURRENCY
    const val MAX_CONCURRENT_RUNS = 8
    private const val PREFS = "automation-scheduler"
    private const val KEY_MAX_CONCURRENT_RUNS = "max_concurrent_runs"

    fun maxConcurrentRuns(context: Context): Int {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val fallback = AgentRuntimeLimitsStore.ensureInitialized(context).automationMaxConcurrentRuns
        val value = if (prefs.contains(KEY_MAX_CONCURRENT_RUNS)) {
            prefs.getInt(KEY_MAX_CONCURRENT_RUNS, fallback)
        } else {
            fallback
        }
        return value.coerceIn(1, MAX_CONCURRENT_RUNS)
    }

    fun setMaxConcurrentRuns(context: Context, value: Int): Int {
        val normalized = value.coerceIn(1, MAX_CONCURRENT_RUNS)
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_MAX_CONCURRENT_RUNS, normalized)
            .apply()
        return normalized
    }
}
