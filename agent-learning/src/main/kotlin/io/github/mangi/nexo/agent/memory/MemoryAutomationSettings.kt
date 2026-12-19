package io.github.mangi.nexo.agent.memory

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import java.time.LocalDate

@kotlinx.serialization.Serializable
data class MemoryAutomationSettings(
    val extractMemory: Boolean = true,
    val idleEnabled: Boolean = true,
    val chargingOnly: Boolean = false,
    val screenOffOnly: Boolean = false,
    val unmeteredOnly: Boolean = false,
    val intervalMinutes: Int = 60,
    val quietMinutes: Int = 1,
    val dailyLimit: Int = 24,
    val batchSize: Int = 4,
    val retentionDays: Int = 30,
    val capturePreferences: Boolean = true,
    val captureDecisions: Boolean = true,
    val captureProcedures: Boolean = true,
)

data class MemoryAutomationDiagnostics(
    val status: String = "尚未整理",
    val lastRunAt: Long = 0L,
    val lastError: String = "",
    val todayExtracted: Int = 0,
    val todaySkipped: Int = 0,
    val todayFailed: Int = 0,
)

object MemoryAutomationSettingsStore {
    private val diagnosticKeys = setOf(
        "status",
        "last_activity",
        "last_run_at",
        "last_error",
        "diag_date",
        "diag_extracted",
        "diag_skipped",
        "diag_failed",
    )

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("nexo_memory_automation", Context.MODE_PRIVATE)
    fun read(context: Context): MemoryAutomationSettings = prefs(context).let { p ->
        MemoryAutomationSettings(p.getBoolean("extract", true), p.getBoolean("idle", true),
            p.getBoolean("charging", false), p.getBoolean("screen_off", false), p.getBoolean("wifi", false),
            p.getInt("interval", 60).coerceIn(15, 1440), p.getInt("quiet", 1).coerceIn(1, 120),
            p.getInt("daily", 24).coerceIn(1, 100), p.getInt("batch", 4).coerceIn(1, 10),
            p.getInt("retention", 30).coerceIn(1, 365), p.getBoolean("preferences", true),
            p.getBoolean("decisions", true), p.getBoolean("procedures", true))
    }
    fun persist(context: Context, s: MemoryAutomationSettings) {
        require(s.intervalMinutes in 15..1440 && s.quietMinutes in 1..120 && s.dailyLimit in 1..100 &&
            s.batchSize in 1..10 && s.retentionDays in 1..365) { "MEMORY_POLICY_RANGE_INVALID" }
        check(prefs(context).edit().putBoolean("extract", s.extractMemory).putBoolean("idle", s.idleEnabled)
            .putBoolean("charging", s.chargingOnly).putBoolean("screen_off", s.screenOffOnly)
            .putBoolean("wifi", s.unmeteredOnly).putInt("interval", s.intervalMinutes)
            .putInt("quiet", s.quietMinutes).putInt("daily", s.dailyLimit).putInt("batch", s.batchSize)
            .putInt("retention", s.retentionDays).putBoolean("preferences", s.capturePreferences)
            .putBoolean("decisions", s.captureDecisions).putBoolean("procedures", s.captureProcedures).commit()) { "MEMORY_POLICY_SAVE_FAILED" }
    }
    fun observe(context: Context) = callbackFlow {
        val p = prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key !in diagnosticKeys) trySend(read(context))
        }
        p.registerOnSharedPreferenceChangeListener(listener)
        trySend(read(context))
        awaitClose { p.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()
    fun touch(context: Context) { prefs(context).edit().putLong("last_activity", System.currentTimeMillis()).apply() }
    fun lastActivity(context: Context): Long = prefs(context).getLong("last_activity", 0)
    fun status(context: Context): String = prefs(context).getString("status", "尚未整理").orEmpty()
    fun status(context: Context, message: String) { prefs(context).edit().putString("status", message).apply() }
    fun observeStatus(context: Context) = callbackFlow {
        val p = prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "status" || key == null) trySend(status(context))
        }
        p.registerOnSharedPreferenceChangeListener(listener)
        trySend(status(context))
        awaitClose { p.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    fun readDiagnostics(context: Context, today: String = LocalDate.now().toString()): MemoryAutomationDiagnostics {
        val p = prefs(context)
        val storedDate = p.getString("diag_date", "").orEmpty()
        val sameDay = storedDate == today
        return MemoryAutomationDiagnostics(
            status = p.getString("status", "尚未整理").orEmpty(),
            lastRunAt = p.getLong("last_run_at", 0L),
            lastError = p.getString("last_error", "").orEmpty(),
            todayExtracted = if (sameDay) p.getInt("diag_extracted", 0) else 0,
            todaySkipped = if (sameDay) p.getInt("diag_skipped", 0) else 0,
            todayFailed = if (sameDay) p.getInt("diag_failed", 0) else 0,
        )
    }

    @Synchronized
    fun recordRunOutcome(
        context: Context,
        extractedDelta: Int = 0,
        skippedDelta: Int = 0,
        failedDelta: Int = 0,
        lastError: String? = null,
        now: Long = System.currentTimeMillis(),
        today: String = LocalDate.now().toString(),
    ) {
        val p = prefs(context)
        val current = readDiagnostics(context, today)
        p.edit()
            .putLong("last_run_at", now)
            .putString("diag_date", today)
            .putInt("diag_extracted", (current.todayExtracted + extractedDelta).coerceAtLeast(0))
            .putInt("diag_skipped", (current.todaySkipped + skippedDelta).coerceAtLeast(0))
            .putInt("diag_failed", (current.todayFailed + failedDelta).coerceAtLeast(0))
            .apply {
                if (lastError != null) putString("last_error", lastError.take(180))
            }
            .apply()
    }

    fun observeDiagnostics(context: Context) = callbackFlow {
        val p = prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key in setOf("status", "last_run_at", "last_error", "diag_date", "diag_extracted", "diag_skipped", "diag_failed")) {
                trySend(readDiagnostics(context))
            }
        }
        p.registerOnSharedPreferenceChangeListener(listener)
        trySend(readDiagnostics(context))
        awaitClose { p.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()
}
