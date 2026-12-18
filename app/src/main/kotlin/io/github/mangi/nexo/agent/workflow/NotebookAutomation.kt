package io.github.mangi.nexo.agent.workflow

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.mangi.nexo.fork.tasks.AgentTaskDatabase
import io.github.mangi.nexo.fork.tasks.AgentTaskWorkScheduler
import io.github.mangi.nexo.fork.tasks.AutomationRepository
import io.github.mangi.nexo.fork.tasks.ProactiveProposalCategory
import io.github.mangi.nexo.fork.tasks.ProactiveProposalDraft
import io.github.mangi.nexo.fork.tasks.ProactiveProposalEntity
import io.github.mangi.nexo.fork.tasks.ProactiveProposalRepository
import io.github.mangi.nexo.fork.tasks.ProactiveProposalUrgency
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal enum class NotebookAutoMode { OFF, ON_SAVE, DAILY }

internal data class NotebookAutoSettings(
    val mode: NotebookAutoMode = NotebookAutoMode.OFF,
    val minuteOfDay: Int = 21 * 60,
    val allowReminders: Boolean = false,
    val enabledSince: Long = 0,
)

internal object NotebookAutomation {
    private const val DAILY = "nexo_notebook_daily"
    internal const val NOTE_ID = "note_id"
    private const val QUEUE_TAG = "nexo_notebook_on_save"
    private const val PREFS = "nexo_notebook_automation"
    private val configGate = Mutex()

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
                    PeriodicWorkRequestBuilder<NotebookAutoWorker>(15, TimeUnit.MINUTES).build())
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
                OneTimeWorkRequestBuilder<NotebookAutoWorker>().setInputData(Data.Builder().putString(NOTE_ID, id).build())
                    .setInitialDelay(5, TimeUnit.SECONDS).addTag(QUEUE_TAG).build())
        } catch (_: IllegalStateException) { Log.w("NotebookAutomation", "Could not queue automatic organization") }
        Unit
    }

    fun dueDate(context: Context, settings: NotebookAutoSettings, now: ZonedDateTime): LocalDate? {
        val today = now.toLocalDate()
        return today.takeIf { now.hour * 60 + now.minute >= settings.minuteOfDay && prefs(context).getString("daily_done", null) != today.toString() }
    }

    suspend fun markDay(context: Context, settings: NotebookAutoSettings, day: LocalDate) = configGate.withLock {
        if (read(context) == settings) prefs(context).edit().putString("daily_done", day.toString()).apply()
    }

    /**
     * When permission mode != FULL_ACCESS (or auto-reminders disabled), route extracted
     * reminders into the Proactive Proposal Inbox instead of silently dropping them.
     */
    internal suspend fun emitReminderProposal(
        context: Context,
        noteId: String,
        quote: String,
        dueAt: Long?,
        zoneId: String,
        repository: ProactiveProposalRepository = ProactiveProposalRepository.forContext(context),
    ): ProactiveProposalEntity? {
        val cleanQuote = quote.trim()
        if (cleanQuote.isEmpty()) return null
        val payload = JSONObject()
            .put("noteId", noteId)
            .put("quote", cleanQuote.take(200))
            .put("zoneId", zoneId)
            .apply { if (dueAt != null) put("dueAt", dueAt) }
            .toString()
        val dedup = "notebook:$noteId:${dueAt ?: 0L}:${cleanQuote.hashCode()}"
        val draft = ProactiveProposalDraft(
            dedupKey = dedup,
            category = ProactiveProposalCategory.NOTEBOOK,
            urgency = ProactiveProposalUrgency.NORMAL,
            title = "笔记提醒建议",
            shortSummary = cleanQuote.take(12),
            actionType = ProactiveProposalRepository.ACTION_CREATE_REMINDER_TASK,
            actionPayloadJson = payload,
            ttlMs = 72L * 60L * 60L * 1_000L,
            cooldownMs = 12L * 60L * 60L * 1_000L,
        )
        return runCatching {
            repository.submit(draft, allowHeadsUpNotification = false).proposal
        }.getOrNull()
    }
}

internal class NotebookAutoWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        val settings = NotebookAutomation.read(ctx)
        val id = inputData.getString(NotebookAutomation.NOTE_ID)
        if (settings.mode != if (id == null) NotebookAutoMode.DAILY else NotebookAutoMode.ON_SAVE) return@withContext Result.success()
        val day = if (id == null) NotebookAutomation.dueDate(ctx, settings, ZonedDateTime.now()) ?: return@withContext Result.success() else null
        try {
            gate.withLock {
                if (settings != NotebookAutomation.read(ctx)) return@withLock Result.success()
                if (day != null && NotebookAutomation.dueDate(ctx, settings, ZonedDateTime.now()) != day) return@withLock Result.success()
                val repository = NotebookRepository(ctx)
                val candidates = repository.autoCandidates(settings.enabledSince, id)
                var failed = false
                for (note in candidates) {
                    if (settings != NotebookAutomation.read(ctx)) return@withLock Result.success()
                    try { organize(repository, note, settings) }
                    catch (error: CancellationException) { throw error }
                    catch (_: Exception) { failed = true; Log.w("NotebookAutomation", "One notebook item could not be organized") }
                }
                if (failed && runAttemptCount < 2) Result.retry()
                else {
                    // If the batch filled, the next daily tick may continue draining the backlog.
                    if (day != null && candidates.size < NOTEBOOK_AUTO_BATCH) NotebookAutomation.markDay(ctx, settings, day)
                    Result.success()
                }
            }
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { if (runAttemptCount < 2) Result.retry() else Result.failure() }
    }

    private suspend fun organize(repository: NotebookRepository, note: NotepadEntry, settings: NotebookAutoSettings) {
        if (note.onDeviceOnly != false) return
        val ctx = applicationContext
        val ai = NotebookAi(ctx, repository)
        val audio = if (note.source.startsWith("recording:")) "${note.source.substringAfter(':')}.wav".takeIf { it in note.attachments } else null
        // Long audio remains available for manual transcription and keeps the worker within its execution window.
        val transcript = if (audio != null && note.transcripts[audio].isNullOrBlank() &&
            repository.attachment(audio).length() in 45L..(3L * io.github.mangi.nexo.agent.voice.SpeechRecorder.MAX_BYTES + 44)) {
            try { ai.transcribe(audio) }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { null }
        } else null
        val source = (note.title + "\n" + note.text + "\n" + note.transcripts.values.joinToString("\n") + "\n" + transcript.orEmpty()).take(12_000)
        val controller = AgentRunController()
        val plan = try {
            if (audio != null && transcript == null && note.transcripts[audio].isNullOrBlank() && note.text.trim() == "[录音](notepad:$audio)") {
                NotebookAutoPlan("原始录音已保存，尚无可整理的转写。", false, emptyList())
            } else {
                val folders = if (note.folderId == null) repository.folders().first().map { it.name }.take(40) else emptyList()
                ai.planAutomatic(source, folders, controller)
            }
        } finally { controller.cancel() }
        if (settings != NotebookAutomation.read(ctx)) return
        repository.applyAutoPlan(note, plan, audio, transcript) {
            if (settings != NotebookAutomation.read(ctx)) return@applyAutoPlan null
            val canSchedule = settings.allowReminders && AgentPermissionPolicy.effectiveMode() == AgentPermissionMode.FULL_ACCESS
            val now = ZonedDateTime.now(ZoneId.systemDefault())
            val labels = plan.reminders.map { quote ->
                val time = notebookReminderTime(quote, note.createdAt, now).takeIf { notebookReminderClause(source, quote) }
                if (canSchedule && time != null) {
                    val key = UUID.nameUUIDFromBytes("notebook:${note.id}:$time:$quote".toByteArray(Charsets.UTF_8)).toString()
                    if (AutomationRepository(AgentTaskDatabase.get(ctx)).createNotebookReminder(key, quote, time, now.zone.id)) {
                        "已加入定时任务 · $quote"
                    } else {
                        NotebookAutomation.emitReminderProposal(ctx, note.id, quote, time, now.zone.id)
                        "待确认 · $quote"
                    }
                } else {
                    NotebookAutomation.emitReminderProposal(ctx, note.id, quote, time, now.zone.id)
                    "待确认 · $quote"
                }
            }
            if (labels.any { it.startsWith("已加入定时任务") }) AgentTaskWorkScheduler.refreshNextDeadline(ctx)
            NotebookAutoResult(plan.summary, labels)
        }
    }

    companion object { private val gate = Mutex() }
}
