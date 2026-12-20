package io.github.mangi.nexo.agent.workflow

import androidx.room.RoomDatabase
import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import android.util.JsonReader
import android.util.Log
import androidx.room.withTransaction
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class NotebookSave(
    val entry: NotepadEntry,
    val conflictCopy: Boolean = false,
    val addedRecordings: List<String> = emptyList(),
)

fun NotepadEntry.withRecordingAttachments(names: List<String>): NotepadEntry {
    val added = names.filterNot { it in attachments }
    return copy(text = text + added.joinToString("") { "\n[录音](notepad:$it)\n" }, attachments = attachments + added)
}

/** State transitions and file recovery share one writer across all notebook callers. */
abstract class NotebookStore(
    context: Context,
    private val database: RoomDatabase,
    private val dao: NotebookDao,
    private val clock: () -> Long,
) {
    protected abstract suspend fun <T> withBackupLock(block: suspend () -> T): T
    protected abstract suspend fun meetingOrigin(room: String, text: String): Boolean?
    protected abstract suspend fun onSaved(id: String)
    protected open fun repairRecording(file: File): Long = repairNotebookRecording(file)

    suspend fun saveInboundMcpNote(title: String, body: String) {
        save(NotepadEntry(
            id = java.util.UUID.randomUUID().toString(), createdAt = clock(),
            title = title, text = body, source = "mcp-inbound", onDeviceOnly = true,
        ))
    }

    suspend fun saveComposerRecording(pcm: ByteArray): NotepadEntry {
        require(pcm.isNotEmpty() && pcm.size % 2 == 0 && pcm.size <= NOTEBOOK_MAX_PCM_BYTES) { "没有可保存的录音" }
        return createRecording { file -> NotebookWavWriter(file).use { it.append(pcm) } }
    }

    private val app = context.applicationContext
    private val files = IndependentNotepadStore(app)

    suspend fun initialize() = write {
        if (dao.metadata("legacy_import_v1") == null) {
            val legacy = files.read()
            val original = File(app.filesDir, "independent-notepad/entries.json")
            if (original.isFile) {
                backUpLegacyNotes(original)
            }
            database.withTransaction {
                check(legacy.entries.distinctBy { it.id }.size == legacy.entries.size) { "旧笔记有重复编号，已保留原文件" }
                legacy.entries.forEach { old ->
                    check(dao.note(old.id) == null) { "旧笔记编号冲突，原文件未修改" }
                    dao.insert(old.copy(revision = 1).toNotebookNote())
                }
                dao.metadata(NotebookMetadata("legacy_import_v1", legacy.revision.toString()))
            }
        }
        recoverRecordingsUnlocked()
        purgeExpiredUnlocked()
    }

    private fun backUpLegacyNotes(original: File) {
        val hash = original.inputStream().use(::sha256)
        val backup = AtomicFile(File(original.parentFile, "entries-before-notebook-$hash.json"))
        if (backup.baseFile.isFile && backup.openRead().use(::sha256) == hash) return
        val output = backup.startWrite()
        try {
            original.inputStream().use { it.copyTo(output) }
            output.fd.sync()
            backup.finishWrite(output)
        } catch (error: Throwable) {
            backup.failWrite(output)
            throw error
        }
        check(backup.openRead().use(::sha256) == hash) { "旧笔记备份校验失败，原文件未修改" }
    }

    private fun sha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun summaries(folder: String, query: String, limit: Int): Flow<List<NotebookSummary>> =
        dao.summaries(folder, folder == "trash", query.trim().take(300), limit.coerceIn(1, 10_000))
    fun folders(): Flow<List<NotebookFolder>> = dao.folders()
    fun transferableSummaries(query: String, limit: Int) = dao.summaries("all", false, query, limit, transferableOnly = true)
    suspend fun hasRestrictedAttachment(name: String) = dao.hasRestrictedAttachment(org.json.JSONObject.quote(name))
    suspend fun read(id: String): NotepadEntry? = withContext(Dispatchers.IO) { dao.note(id)?.entry() }
    suspend fun lastEditor(): NotepadEntry? = withContext(Dispatchers.IO) {
        dao.metadata("last_editor")?.value?.let { dao.note(it)?.entry() }?.takeIf { it.deletedAt == null }
    }
    suspend fun rememberEditor(id: String?) = write { dao.metadata(NotebookMetadata("last_editor", id.orEmpty())) }

    suspend fun save(edited: NotepadEntry, retainVersion: Boolean = false, reason: String = "编辑前",
        base: NotepadEntry? = null) = write {
        require(edited.title.length <= 300 && edited.text.length <= 256_000 && edited.draft.length <= 64_000) { "笔记超过长度限制" }
        require(edited.attachments.size <= 100 && edited.attachments.distinct().size == edited.attachments.size) { "附件数量或编号无效" }
        edited.attachments.forEach { files.attachment(it) } // retain missing legacy attachment references without blocking text recovery
        val origin = when {
            edited.revision != 0L -> edited.onDeviceOnly
            edited.source.startsWith("meeting:") -> try {
                meetingOrigin(edited.source.substringAfter(':'), edited.text)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null // Preserve the local save even if the original meeting is unavailable.
            }
            edited.source.startsWith("notepad:") -> dao.note(edited.source.substringAfter(':'))?.onDeviceOnly
            edited.source == "notebook-ai" -> false // generateHome builds drafts exclusively from transferable sources
            else -> edited.onDeviceOnly
        }
        database.withTransaction {
            val current = dao.note(edited.id)?.entry()
            val folder = edited.folderId?.takeIf { dao.folder(it) != null }
            val restriction = when {
                origin == true || current?.onDeviceOnly == true -> true
                current != null && current.onDeviceOnly == null -> null
                else -> origin
            }
            val normal = edited.withEditorChanges(edited.text, edited.attachments).copy(folderId = folder, onDeviceOnly = restriction)
            val concurrent = current == null && edited.revision > 0 || current != null && current.revision != edited.revision
            val addedRecordings = if (concurrent && current != null && base != null && base.id == edited.id &&
                base.revision == edited.revision && base.deletedAt == null) {
                val added = current.attachments.filterNot { it in base.attachments }
                val merged = normal.withRecordingAttachments(added)
                added.takeIf { it.isNotEmpty() && it.all { name -> name.endsWith(".wav") } &&
                    current.revision == base.revision + it.size &&
                    base.withRecordingAttachments(it).copy(revision = current.revision, updatedAt = current.updatedAt) == current &&
                    merged.text.length <= 256_000 && merged.attachments.size <= 100 }.orEmpty()
            } else emptyList()
            if (concurrent && addedRecordings.isEmpty()) {
                // Never replace a concurrently changed note, including a note moved to the trash.
                val copy = normal.copy(id = UUID.randomUUID().toString(), revision = 1, deletedAt = null,
                    title = "${edited.displayTitle().take(270)} · 冲突副本", createdAt = clock(), updatedAt = clock(),
                    source = "conflict:${edited.id}:${edited.revision}", pinned = false)
                dao.insert(copy.toNotebookNote())
                dao.metadata(NotebookMetadata("last_editor", copy.id))
                return@withTransaction NotebookSave(copy, true)
            }
            val merged = normal.withRecordingAttachments(addedRecordings)
            if (current != null && merged.copy(revision = current.revision, updatedAt = current.updatedAt) == current) {
                return@withTransaction NotebookSave(current, addedRecordings = addedRecordings)
            }
            if (retainVersion && current != null) saveVersion(current, reason)
            val next = merged.copy(revision = (current?.revision ?: 0) + 1,
                updatedAt = maxOf(clock(), (current?.updatedAt ?: 0) + 1))
            if (current == null) dao.insert(next.toNotebookNote()) else dao.update(next.toNotebookNote())
            dao.metadata(NotebookMetadata("last_editor", next.id))
            NotebookSave(next, addedRecordings = addedRecordings)
        }
    }

    suspend fun mutate(ids: Set<String>, action: String, folderId: String? = null) = write {
        database.withTransaction {
            require(folderId == null || dao.folder(folderId) != null) { "文件夹已不存在" }
            ids.forEach { id ->
                val old = dao.note(id)?.entry() ?: return@forEach
                val next = when (action) {
                    "pin" -> old.copy(pinned = true)
                    "unpin" -> old.copy(pinned = false)
                    "move" -> old.copy(folderId = folderId)
                    "trash" -> old.copy(deletedAt = clock())
                    "restore" -> old.copy(deletedAt = null, folderId = old.folderId?.takeIf { dao.folder(it) != null })
                    "purge" -> {
                        check(old.deletedAt != null) { "请先将笔记移入最近删除" }
                        removeUnlocked(id); return@forEach
                    }
                    else -> error("未知笔记操作")
                }
                dao.update(next.copy(revision = old.revision + 1, updatedAt = maxOf(clock(), old.updatedAt + 1)).toNotebookNote())
            }
        }
        if (action == "purge") cleanupUnreferencedUnlocked()
    }

    suspend fun createFolder(name: String): NotebookFolder = write {
        val clean = name.trim()
        require(clean.isNotEmpty() && clean.length <= 80) { "文件夹名称需为 1～80 字" }
        NotebookFolder(UUID.randomUUID().toString(), clean, clock()).also { dao.insertFolder(it) }
    }

    suspend fun versions(id: String): List<NotebookVersionSummary> = withContext(Dispatchers.IO) { dao.versions(id) }
    suspend fun restoreVersion(id: String, versionId: String, revision: Long): NotebookSave {
        val version = withContext(Dispatchers.IO) { requireNotNull(dao.version(versionId)) { "历史版本已不存在" } }
        require(version.noteId == id)
        val current = requireNotNull(read(id)) { "笔记已不存在" }
        return save(notebookEntry(version.snapshot).copy(revision = revision, deletedAt = current.deletedAt,
            folderId = current.folderId, pinned = current.pinned), retainVersion = true, reason = "恢复历史版本前")
    }

    suspend fun legacyPreview(): List<NotepadEntry> = withContext(Dispatchers.IO) {
        val sources = dao.sources().toSet()
        files.legacyEntries().filter { it.source !in sources }
    }
    suspend fun importLegacy(candidates: List<NotepadEntry>) = write {
        database.withTransaction {
            val existing = dao.sources().toSet()
            candidates.distinctBy { it.source }.filter { it.source.startsWith("legacy:") && it.source !in existing }.forEach {
                dao.insert(it.copy(revision = 1).toNotebookNote())
            }
        }
    }

    suspend fun importAttachment(uri: Uri): String = write { files.copyAttachment(uri) }
    suspend fun saveAudio(bytes: ByteArray): String = write { files.saveAudio(bytes) }
    fun attachment(name: String): File = files.attachment(name)

    fun autoResult(id: String, revision: Long): Flow<NotebookAutoResult?> = dao.observeMetadata("auto-result:$id").map { row ->
        row?.value?.takeIf { it.startsWith("$revision\n") }?.let(NotebookAutoResult::decode)
    }

    suspend fun autoCandidates(since: Long, id: String?): List<NotepadEntry> = withContext(Dispatchers.IO) {
        dao.autoCandidates(since, id, NOTEBOOK_AUTO_BATCH).map { it.entry() }
    }

    suspend fun applyAutoPlan(note: NotepadEntry, plan: NotebookAutoPlan, audio: String?, transcript: String?,
        buildResult: suspend () -> NotebookAutoResult?) = write {
        val current = dao.note(note.id)?.entry() ?: return@write
        if (current.onDeviceOnly != false || current.deletedAt != null || current.revision != note.revision ||
            dao.metadata("last_editor")?.value == note.id) return@write
        val result = buildResult() ?: return@write
        database.withTransaction {
            // Reminder processing can suspend while another writer edits or trashes the note.
            if (dao.note(note.id)?.entry() != current || dao.metadata("last_editor")?.value == note.id) {
                return@withTransaction
            }
            val folder = if (current.folderId != null) null else when {
                plan.archive -> dao.folderByName("归档") ?: NotebookFolder(UUID.randomUUID().toString(), "归档", clock()).also { dao.insertFolder(it) }
                else -> plan.folder?.let { dao.folderByName(it) }
            }
            val next = current.copy(folderId = folder?.id ?: current.folderId,
                transcripts = if (transcript != null && audio != null && audio in current.attachments) current.transcripts + (audio to transcript) else current.transcripts)
            val revision = if (next != current) {
                val updated = next.copy(revision = current.revision + 1)
                dao.update(updated.toNotebookNote())
                updated.revision
            } else current.revision
            dao.metadata(NotebookMetadata("auto-result:${note.id}", result.encode(revision)))
        }
    }

    protected suspend fun createRecording(writeAudio: (File) -> Unit): NotepadEntry = write {
        val recordings = NotebookRecordingFiles(app)
        val draft = recordings.create(noteId = null, folderId = null)
        // If committing fails, keep the journal and WAV for the existing recovery path.
        writeAudio(recordings.audio(draft))
        checkNotNull(completeRecordingUnlocked(draft))
    }.also { onSaved(it.id) }

    suspend fun completeRecording(draft: NotebookRecordingDraft): NotepadEntry? = write { completeRecordingUnlocked(draft) }
        .also { if (it != null) onSaved(it.id) }

    suspend fun editingFinished(id: String) = onSaved(id)
    suspend fun recoverRecordings(): Int = write { recoverRecordingsUnlocked() }

    private suspend fun recoverRecordingsUnlocked(): Int = NotebookRecordingFiles(app).pending().count { draft ->
        try { completeRecordingUnlocked(draft) != null }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) {
            Log.w("NotebookRecording", "One recording could not be recovered; retained its files")
            false
        }
    }

    private suspend fun completeRecordingUnlocked(draft: NotebookRecordingDraft): NotepadEntry? {
        val recordings = NotebookRecordingFiles(app)
        val bytes = repairRecording(recordings.audio(draft))
        if (bytes == 0L) { recordings.discard(draft); return null }
        val result = database.withTransaction {
            val existing = dao.note(draft.noteId)?.entry()
            if (existing != null && draft.audioName in existing.attachments) return@withTransaction existing
            val fallbackId = "recording-${draft.id}"
            dao.note(fallbackId)?.entry()?.let {
                check(draft.audioName in it.attachments) { "录音笔记编号冲突，原录音已保留" }
                return@withTransaction it
            }
            val added = listOf(draft.audioName)
            val next = existing?.takeIf { it.deletedAt == null }?.withRecordingAttachments(added)
            if (next != null && next.attachments.size <= 100 && next.text.length <= 256_000) {
                saveVersion(requireNotNull(existing), "添加录音前")
                val updated = next.copy(revision = next.revision + 1, updatedAt = maxOf(clock(), next.updatedAt + 1))
                dao.update(updated.toNotebookNote())
                return@withTransaction updated
            }
            val title = "语音笔记"
            val note = NotepadEntry(if (existing == null) draft.noteId else fallbackId, draft.createdAt, "",
                folderId = draft.folderId?.takeIf { dao.folder(it) != null }, title = title,
                updatedAt = clock(), revision = 1, source = "recording:${draft.id}",
                onDeviceOnly = if (draft.existingNote) existing?.onDeviceOnly else false).withRecordingAttachments(added)
            dao.insert(note.toNotebookNote())
            note
        }
        recordings.acknowledge(draft)
        return result
    }

    private suspend fun saveVersion(note: NotepadEntry, reason: String) {
        dao.version(NotebookVersion(UUID.randomUUID().toString(), note.id, clock(), reason, note.notebookJson()))
    }
    private suspend fun purgeExpiredUnlocked() {
        val expired = dao.expiredIds(clock() - 30L * 86_400_000)
        if (expired.isEmpty()) return
        database.withTransaction { expired.forEach { removeUnlocked(it) } }
        cleanupUnreferencedUnlocked()
    }
    private suspend fun removeUnlocked(id: String) {
        dao.deleteMetadata("auto-result:$id")
        dao.deleteVersions(id)
        dao.delete(id)
    }
    private suspend fun cleanupUnreferencedUnlocked() {
        val cutoff = clock() - 86_400_000 // A newly copied attachment may still be awaiting autosave.
        val candidates = File(app.filesDir, "independent-notepad").listFiles().orEmpty()
            .filter { attachmentName.matches(it.name) && it.isFile && it.lastModified() < cutoff }
            .mapTo(mutableSetOf()) { it.name }
        if (candidates.isEmpty()) return
        candidates.removeAll(NotebookRecordingFiles(app).protectedAudioNames())
        if (candidates.isEmpty()) return

        var position = Long.MIN_VALUE
        while (candidates.isNotEmpty()) {
            val rows = dao.noteAttachmentRows(position, 128)
            if (rows.isEmpty()) break
            rows.forEach { row ->
                JsonReader(row.json.reader()).use { it.readNotebookAttachmentNames(candidates::remove) }
            }
            position = rows.last().position
        }
        if (candidates.isEmpty()) return
        files.forEachLegacyAttachment(candidates::remove)

        position = Long.MIN_VALUE
        while (candidates.isNotEmpty()) {
            // Historical revisions keep attachments inside the full JSON snapshot.
            val rows = dao.versionAttachmentRows(position, 4)
            if (rows.isEmpty()) break
            rows.forEach { row ->
                JsonReader(row.json.reader()).use { it.readNotebookEntryAttachments(candidates::remove) }
            }
            position = rows.last().position
        }
        candidates.forEach { files.attachment(it).delete() }
    }
    private suspend fun <T> write(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        gate.withLock { withBackupLock(block) }
    }
    companion object {
        private val gate = Mutex()
        private val attachmentName = Regex("[0-9a-f-]{36}\\.[a-z0-9]{1,10}")
    }
}
