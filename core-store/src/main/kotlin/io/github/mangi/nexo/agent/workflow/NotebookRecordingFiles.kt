package io.github.mangi.nexo.agent.workflow

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.util.UUID
import org.json.JSONObject

data class NotebookRecordingDraft(
    val id: String, val noteId: String, val audioName: String, val createdAt: Long,
    val folderId: String?, val existingNote: Boolean,
)

/** Audio is written to disk as it arrives; the journal is removed only after Room accepts it. */
class NotebookRecordingFiles(context: Context) {
    private val root = File(context.applicationContext.filesDir, "independent-notepad").apply { mkdirs() }
    private val journals = File(root, "recordings").apply { mkdirs() }

    fun create(noteId: String?, folderId: String?, activate: Boolean = false): NotebookRecordingDraft = synchronized(journalLock) {
        val id = UUID.randomUUID().toString()
        val draft = NotebookRecordingDraft(id, noteId ?: UUID.randomUUID().toString(), "$id.wav",
            System.currentTimeMillis(), folderId, noteId != null)
        val record = JSONObject().put("id", id).put("noteId", draft.noteId).put("audioName", draft.audioName)
            .put("createdAt", draft.createdAt).put("folderId", folderId).put("existingNote", draft.existingNote)
        val atomic = journal(id)
        if (activate) check(activeId == null) { "已有笔记录音正在进行" }
        val output = atomic.startWrite()
        try {
            output.write(record.toString().toByteArray(Charsets.UTF_8))
            output.fd.sync()
            atomic.finishWrite(output)
            check(atomic.baseFile.isFile) { "录音恢复记录写入失败" }
        } catch (error: Exception) {
            atomic.failWrite(output)
            throw error
        }
        if (activate) activeId = id
        draft
    }

    fun pending(): List<NotebookRecordingDraft> = synchronized(journalLock) {
        journalIds().filter { it != activeId }.mapNotNull { id ->
            try {
                val json = journal(id).openRead().bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
                require(json.getString("id") == id && json.getString("audioName") == "$id.wav")
                val noteId = json.getString("noteId")
                require(noteId.isNotBlank() && noteId.length <= 512)
                NotebookRecordingDraft(id, noteId, "$id.wav", json.getLong("createdAt"),
                    json.optString("folderId").takeUnless { it.isBlank() || it == "null" }, json.optBoolean("existingNote"))
            } catch (_: Exception) {
                Log.w("NotebookRecording", "Could not read one recording journal; retained its files")
                null
            }
        }
    }

    fun protectedAudioNames(): Set<String> = synchronized(journalLock) {
        (journalIds() + listOfNotNull(activeId)).mapTo(mutableSetOf()) { "$it.wav" }
    }

    private fun journalIds() = journals.listFiles().orEmpty().mapNotNull { file ->
        file.name.removeSuffix(".bak").removeSuffix(".json").takeIf { it.matches(ID) }
    }.distinct()
    private fun journal(id: String) = AtomicFile(File(journals, "$id.json"))

    fun audio(draft: NotebookRecordingDraft): File {
        require(draft.id.matches(ID) && draft.audioName == "${draft.id}.wav")
        return File(root, draft.audioName)
    }

    fun acknowledge(draft: NotebookRecordingDraft) = synchronized(journalLock) { journal(draft.id).delete() }
    fun discard(draft: NotebookRecordingDraft) = synchronized(journalLock) {
        // A failed delete must not let an abandoned recording become a note on the next launch.
        acknowledge(draft)
        audio(draft).delete()
    }

    fun deactivate(draft: NotebookRecordingDraft) = synchronized(journalLock) {
        if (activeId == draft.id) activeId = null
    }

    companion object {
        private val ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val journalLock = Any()
        private var activeId: String? = null
    }
}
