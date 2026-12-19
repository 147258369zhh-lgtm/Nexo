package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import java.time.Instant
import java.time.ZonedDateTime
import kotlinx.coroutines.channels.awaitClose

data class AutoBackupSettings(
    val enabled: Boolean = false,
    val tree: String = "",
    val days: Int = 3,
    val hour: Int = 3,
    val keep: Int = 7,
    val chargingOnly: Boolean = true,
    val options: NexoBackupOptions = NexoBackupOptions(),
    /** Avoid metered networks when the selected document provider uploads the archive. */
    val unmeteredOnly: Boolean = true,
)

object AutoBackupStore {
    private fun prefs(context: Context) = context.getSharedPreferences("nexo_auto_backup", Context.MODE_PRIVATE)
    fun observeSettings(context: Context): kotlinx.coroutines.flow.Flow<AutoBackupSettings> = kotlinx.coroutines.flow.callbackFlow {
        val preferences = prefs(context.applicationContext)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key != "status" && key != "last_success" && key != "schedule_key") trySend(read(context))
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        trySend(read(context))
        awaitClose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    fun observeStatus(context: Context): kotlinx.coroutines.flow.Flow<Pair<String, Long>> = kotlinx.coroutines.flow.callbackFlow {
        val preferences = prefs(context.applicationContext)
        fun publish() { trySend(status(context) to lastSuccess(context)) }
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "status" || key == "last_success") publish()
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        publish()
        awaitClose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    fun read(context: Context): AutoBackupSettings {
        val p = prefs(context)
        val format = NexoBackupFormat.entries.firstOrNull { it.name == p.getString("format", "FULL") } ?: NexoBackupFormat.FULL
        val contents = p.getStringSet("contents", NexoBackupContent.entries.map { it.name }.toSet()).orEmpty()
        val rawModules = p.getStringSet("selected_modules", null)
        // A missing key is the legacy all-modules default. An explicit selection may
        // shrink when a module is retired, but must never expand to unrelated data.
        val selectedModules = rawModules?.mapNotNull(BackupModuleId::fromWireId)?.toSet() ?: BackupModuleId.ALL
        val compression = NexoBackupCompression.entries.firstOrNull { it.name == p.getString("compression", "FAST") }
            ?: NexoBackupCompression.FAST
        return AutoBackupSettings(p.getBoolean("enabled", false), p.getString("tree", "").orEmpty(),
            p.getInt("days", 3).coerceIn(1, 30), p.getInt("hour", 3).coerceIn(0, 23), p.getInt("keep", 7).coerceIn(1, 30),
            p.getBoolean("charging", true), NexoBackupOptions(
                format = format,
                contents = NexoBackupContent.entries.filter { it.name in contents }.toSet(),
                selectedModules = selectedModules,
                includeAppFiles = p.getBoolean("include_files", false),
                includeNotepad = p.getBoolean("include_notepad", true),
                compression = compression,
            ), p.getBoolean("unmetered", true))
    }
    fun save(context: Context, value: AutoBackupSettings) {
        value.options.validated()
        check(prefs(context).edit().putBoolean("enabled", value.enabled).putString("tree", value.tree)
            .putInt("days", value.days.coerceIn(1, 30)).putInt("hour", value.hour.coerceIn(0, 23)).putInt("keep", value.keep.coerceIn(1, 30))
            .putBoolean("charging", value.chargingOnly).putString("format", value.options.format.name)
            .putStringSet("contents", value.options.contents.map { it.name }.toSet())
            .putStringSet("selected_modules", value.options.selectedModules.map { it.wireId }.toSet())
            .putBoolean("include_files", value.options.includeAppFiles)
            .putBoolean("include_notepad", value.options.includeNotepad)
            .putString("compression", value.options.compression.name)
            .putBoolean("unmetered", value.unmeteredOnly).commit())
    }
    fun lastSuccess(context: Context) = prefs(context).getLong("last_success", 0)
    fun scheduleKey(context: Context) = prefs(context).getString("schedule_key", "")
    fun scheduleKey(context: Context, value: String) { prefs(context).edit().putString("schedule_key", value).commit() }
    fun status(context: Context): String = prefs(context).getString("status", "尚未自动备份").orEmpty()
    fun status(context: Context, value: String, success: Boolean = false) {
        prefs(context).edit().putString("status", value).apply {
            if (success) putLong("last_success", System.currentTimeMillis())
        }.commit()
    }
}

object AutoBackupSchedule {
    fun isOverdue(settings: AutoBackupSettings, lastSuccess: Long, now: ZonedDateTime = ZonedDateTime.now()): Boolean =
        lastSuccess > 0 && isDue(settings, lastSuccess, now)

    fun isDue(settings: AutoBackupSettings, lastSuccess: Long, now: ZonedDateTime = ZonedDateTime.now()): Boolean =
        lastSuccess <= 0 || !now.isBefore(due(settings, lastSuccess, now))

    fun nextAttempt(settings: AutoBackupSettings, lastSuccess: Long, now: ZonedDateTime): ZonedDateTime {
        var slot = now.toLocalDate().atTime(settings.hour, 0).atZone(now.zone)
        if (!slot.isAfter(now)) slot = slot.plusDays(1)
        val due = lastSuccess.takeIf { it > 0 }?.let { due(settings, it, now) }
        return if (due != null && due.isAfter(slot)) due else slot
    }

    private fun due(settings: AutoBackupSettings, lastSuccess: Long, now: ZonedDateTime): ZonedDateTime =
        Instant.ofEpochMilli(lastSuccess).atZone(now.zone).toLocalDate().plusDays(settings.days.toLong())
            .atTime(settings.hour, 0).atZone(now.zone)
}
