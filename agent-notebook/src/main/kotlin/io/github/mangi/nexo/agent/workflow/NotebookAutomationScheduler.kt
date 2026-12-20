package io.github.mangi.nexo.agent.workflow

import android.content.Context
import android.util.Log
import androidx.work.ListenableWorker
import androidx.work.ListenableWorker.Result
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import java.time.LocalDate
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class NotebookAutoMode { OFF, ON_SAVE, DAILY }

data class NotebookAutoSettings(
    val mode: NotebookAutoMode = NotebookAutoMode.OFF,
    val minuteOfDay: Int = 21 * 60,
    val allowReminders: Boolean = false,
    val enabledSince: Long = 0,
)

class NotebookAutomationScheduler(private val worker: Class<out ListenableWorker>) {
    private companion object {
        val gate = Mutex()
        const val DAILY = "nexo_notebook_daily"
        const val NOTE_ID = "note_id"
        const val QUEUE_TAG = "nexo_notebook_on_save"
        const val PREFS = "nexo_notebook_automation"
        val configGate = Mutex()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun read(context: Context): NotebookAutoSettings {
        val values = prefs(context).all
        val mode = NotebookAutoMode.entries.firstOrNull { it.name == values["mode"] } ?: NotebookAutoMode.OFF
        return NotebookAutoSettings(mode, (values["minute"] as? Int ?: 1260).coerceIn(0, 1439),
            values["reminders"] == true, values["since"] as? Long ?: 0L)
    }

    suspend fun update(context: Context, value: NotebookAutoSettings): NotebookAutoSettings = withContext(Dispatchers.IO) {
        configGate.withLock {
            val previous = read(context)
            val current = value.copy(enabledSince = when {
                value.mode == NotebookAutoMode.OFF -> 0
                previous.mode != NotebookAutoMode.OFF -> previous.enabledSince
                else -> System.currentTimeMillis()
            })
            val manager = WorkManager.getInstance(context)
            check(prefs(context).edit().putString("mode", current.mode.name).putInt("minute", current.minuteOfDay)
                .putBoolean("reminders", current.allowReminders).putLong("since", current.enabledSince)
                .apply { if (previous.mode != current.mode || previous.minuteOfDay != current.minuteOfDay) remove("daily_done") }
                .commit()) { "无法保存记事本设置" }
            if (current.mode == NotebookAutoMode.DAILY) {
                manager.enqueueUniquePeriodicWork(DAILY, ExistingPeriodicWorkPolicy.KEEP,
                    PeriodicWorkRequest.Builder(worker, 15, TimeUnit.MINUTES).build())
            } else manager.cancelUniqueWork(DAILY)
            if (current.mode != NotebookAutoMode.ON_SAVE) manager.cancelAllWorkByTag(QUEUE_TAG)
            current
        }
    }

    /** Called after the recording commits, or when the writer finishes editing. */
    suspend fun onSaved(context: Context, id: String) = withContext(Dispatchers.IO) {
        if (read(context).mode != NotebookAutoMode.ON_SAVE) return@withContext
        try {
            WorkManager.getInstance(context).enqueueUniqueWork("$QUEUE_TAG:$id", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequest.Builder(worker).setInputData(Data.Builder().putString(NOTE_ID, id).build())
                    .setInitialDelay(5, TimeUnit.SECONDS).addTag(QUEUE_TAG).build())
        } catch (_: IllegalStateException) { Log.w("NotebookAutomation", "Could not queue automatic organization") }
        Unit
    }

    private fun dueDate(context: Context, settings: NotebookAutoSettings, now: ZonedDateTime): LocalDate? {
        val today = now.toLocalDate()
        return today.takeIf { now.hour * 60 + now.minute >= settings.minuteOfDay && prefs(context).getString("daily_done", null) != today.toString() }
    }

    private suspend fun markDay(context: Context, settings: NotebookAutoSettings, day: LocalDate) = configGate.withLock {
        if (read(context) == settings) prefs(context).edit().putString("daily_done", day.toString()).apply()
    }

    suspend fun run(
        ctx: Context,
        inputData: Data,
        runAttemptCount: Int,
        open: () -> NotebookAutoOrganizer,
    ): Result = withContext(Dispatchers.IO) {
        val settings = read(ctx)
        val id = inputData.getString(NOTE_ID)
        if (settings.mode != if (id == null) NotebookAutoMode.DAILY else NotebookAutoMode.ON_SAVE) return@withContext Result.success()
        val day = if (id == null) dueDate(ctx, settings, ZonedDateTime.now()) ?: return@withContext Result.success() else null
        try {
            gate.withLock {
                if (settings != read(ctx)) return@withLock Result.success()
                if (day != null && dueDate(ctx, settings, ZonedDateTime.now()) != day) return@withLock Result.success()
                val organizer = open()
                val candidates = organizer.notes.autoCandidates(settings.enabledSince, id)
                var failed = false
                for (note in candidates) {
                    if (settings != read(ctx)) return@withLock Result.success()
                    try { organizer.organize(note, settings) { settings == read(ctx) } }
                    catch (error: CancellationException) { throw error }
                    catch (_: Exception) { failed = true; Log.w("NotebookAutomation", "One notebook item could not be organized") }
                }
                if (failed && runAttemptCount < 2) Result.retry()
                else {
                    // If the batch filled, the next daily tick may continue draining the backlog.
                    if (day != null && candidates.size < NOTEBOOK_AUTO_BATCH) markDay(ctx, settings, day)
                    Result.success()
                }
            }
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { if (runAttemptCount < 2) Result.retry() else Result.failure() }
    }
}
