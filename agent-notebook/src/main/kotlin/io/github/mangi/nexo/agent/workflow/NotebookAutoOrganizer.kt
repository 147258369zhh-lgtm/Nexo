package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.voice.SpeechCaptureFormat
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

class NotebookAutoOrganizer(
    internal val notes: NotebookStore,
    private val transcribe: suspend (String) -> String,
    private val planAutomatic: suspend (String, List<String>) -> NotebookAutoPlan,
    private val hasFullAccess: suspend () -> Boolean,
    private val schedule: suspend (String, String, Long, String) -> Boolean,
    private val propose: suspend (String, String, Long?, String) -> Unit,
    private val refreshNextDeadline: suspend () -> Unit,
) {
    internal suspend fun organize(note: NotepadEntry, settings: NotebookAutoSettings, stillEnabled: () -> Boolean) {
        if (note.onDeviceOnly != false) return
        val audio = if (note.source.startsWith("recording:")) "${note.source.substringAfter(':')}.wav".takeIf { it in note.attachments } else null
        // Long audio remains available for manual transcription and keeps the worker within its execution window.
        val transcript = if (audio != null && note.transcripts[audio].isNullOrBlank() &&
            notes.attachment(audio).length() in 45L..(3L * SpeechCaptureFormat.MAX_BYTES + 44)) {
            try { transcribe(audio) }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { null }
        } else null
        val source = (note.title + "\n" + note.text + "\n" + note.transcripts.values.joinToString("\n") + "\n" + transcript.orEmpty()).take(12_000)
        val plan = if (audio != null && transcript == null && note.transcripts[audio].isNullOrBlank() && note.text.trim() == "[录音](notepad:$audio)") {
            NotebookAutoPlan("原始录音已保存，尚无可整理的转写。", false, emptyList())
        } else {
            val folders = if (note.folderId == null) notes.folders().first().map { it.name }.take(40) else emptyList()
            planAutomatic(source, folders)
        }
        if (!stillEnabled()) return
        notes.applyAutoPlan(note, plan, audio, transcript) {
            if (!stillEnabled()) return@applyAutoPlan null
            val canSchedule = settings.allowReminders && hasFullAccess()
            val now = ZonedDateTime.now(ZoneId.systemDefault())
            val labels = plan.reminders.map { quote ->
                val time = notebookReminderTime(quote, note.createdAt, now).takeIf { notebookReminderClause(source, quote) }
                if (canSchedule && time != null) {
                    val key = UUID.nameUUIDFromBytes("notebook:${note.id}:$time:$quote".toByteArray(Charsets.UTF_8)).toString()
                    if (schedule(key, quote, time, now.zone.id)) {
                        "已加入定时任务 · $quote"
                    } else {
                        propose(note.id, quote, time, now.zone.id)
                        "待确认 · $quote"
                    }
                } else {
                    propose(note.id, quote, time, now.zone.id)
                    "待确认 · $quote"
                }
            }
            if (labels.any { it.startsWith("已加入定时任务") }) refreshNextDeadline()
            NotebookAutoResult(plan.summary, labels)
        }
    }
}
