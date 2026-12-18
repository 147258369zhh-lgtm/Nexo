package io.github.mangi.nexo.agent.workflow

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject

@Entity(tableName = "notes", indices = [Index("folderId"), Index(value = ["deletedAt", "pinned", "updatedAt"])])
data class NotebookNote(
    @PrimaryKey val id: String, val title: String, val text: String, val preview: String,
    val createdAt: Long, val updatedAt: Long, val folderId: String?, val pinned: Boolean,
    val deletedAt: Long?, val revision: Long, val attachments: String, val attachmentCount: Int,
    val thumbnail: String?, val draft: String, val source: String, val transcripts: String,
    val transcriptsInText: String,
    val onDeviceOnly: Boolean?,
)

data class NotebookSummary(
    val id: String, val title: String, val preview: String, val updatedAt: Long,
    val folderId: String?, val pinned: Boolean, val deletedAt: Long?, val revision: Long,
    val attachmentCount: Int, val thumbnail: String?, val recording: String? = null,
)

@Entity(tableName = "folders", indices = [Index(value = ["name"], unique = true)])
data class NotebookFolder(@PrimaryKey val id: String, val name: String, val createdAt: Long)

@Entity(tableName = "versions", indices = [Index("noteId")])
data class NotebookVersion(
    @PrimaryKey val id: String, val noteId: String, val createdAt: Long, val reason: String, val snapshot: String,
)

data class NotebookVersionSummary(val id: String, val createdAt: Long, val reason: String)

data class NotebookAttachmentReferenceRow(val position: Long, val json: String)

@Entity(tableName = "notebook_metadata")
data class NotebookMetadata(@PrimaryKey val key: String, val value: String)

@Dao
interface NotebookDao {
    @Query("""SELECT id, title, preview, updatedAt, folderId, pinned, deletedAt, revision, attachmentCount, thumbnail,
        CASE WHEN source LIKE 'recording:%' AND instr(attachments, substr(source, 11) || '.wav') > 0
            THEN substr(source, 11) || '.wav' ELSE NULL END AS recording
        FROM notes WHERE
        ((:trash = 1 AND deletedAt IS NOT NULL) OR (:trash = 0 AND deletedAt IS NULL))
        AND (:folder = 'all' OR :folder = 'trash' OR (:folder = 'unfiled' AND folderId IS NULL) OR folderId = :folder)
        AND (:transferableOnly = 0 OR onDeviceOnly = 0)
        AND (:query = '' OR instr(lower(title), lower(:query)) > 0 OR instr(lower(text), lower(:query)) > 0
            OR instr(lower(transcripts), lower(:query)) > 0)
        ORDER BY pinned DESC, updatedAt DESC, id LIMIT :limit""")
    fun summaries(folder: String, trash: Boolean, query: String, limit: Int, transferableOnly: Boolean = false): Flow<List<NotebookSummary>>
    @Query("SELECT EXISTS(SELECT 1 FROM notes WHERE onDeviceOnly IS NOT 0 AND instr(attachments, :quotedName) > 0)")
    suspend fun hasRestrictedAttachment(quotedName: String): Boolean
    @Query("SELECT * FROM notes WHERE id = :id") suspend fun note(id: String): NotebookNote?
    @Query("""SELECT n.* FROM notes n LEFT JOIN notebook_metadata m ON m.`key` = 'auto-result:' || n.id
        WHERE n.deletedAt IS NULL AND n.updatedAt >= :since AND n.source != 'notebook-ai' AND n.onDeviceOnly = 0
        AND (:id IS NULL OR n.id = :id) AND (m.value IS NULL OR m.value NOT LIKE n.revision || char(10) || '%')
        AND n.id != COALESCE((SELECT value FROM notebook_metadata WHERE `key` = 'last_editor'), '')
        ORDER BY n.updatedAt, n.id LIMIT :limit""")
    suspend fun autoCandidates(since: Long, id: String?, limit: Int): List<NotebookNote>
    @Query("SELECT * FROM notebook_metadata WHERE `key` = :key") fun observeMetadata(key: String): Flow<NotebookMetadata?>
    @Query("SELECT * FROM notes") suspend fun allNotes(): List<NotebookNote>
    @Query("SELECT id FROM notes WHERE deletedAt IS NOT NULL AND deletedAt < :before") suspend fun expiredIds(before: Long): List<String>
    @Query("SELECT rowid AS position, attachments AS json FROM notes WHERE rowid > :after AND attachments != '[]' ORDER BY rowid LIMIT :limit")
    suspend fun noteAttachmentRows(after: Long, limit: Int): List<NotebookAttachmentReferenceRow>
    @Query("SELECT source FROM notes WHERE source != ''") suspend fun sources(): List<String>
    @Query("SELECT * FROM folders ORDER BY name COLLATE NOCASE") fun folders(): Flow<List<NotebookFolder>>
    @Query("SELECT * FROM folders WHERE id = :id") suspend fun folder(id: String): NotebookFolder?
    @Query("SELECT * FROM folders WHERE name = :name LIMIT 1") suspend fun folderByName(name: String): NotebookFolder?
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insert(note: NotebookNote)
    @Update suspend fun update(note: NotebookNote)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertFolder(folder: NotebookFolder)
    @Query("DELETE FROM folders WHERE id = :id") suspend fun deleteFolder(id: String)
    @Query("UPDATE folders SET name = :name WHERE id = :id") suspend fun renameFolder(id: String, name: String)
    @Query("DELETE FROM notes WHERE id = :id") suspend fun delete(id: String)
    @Query("SELECT * FROM notebook_metadata WHERE `key` = :key") suspend fun metadata(key: String): NotebookMetadata?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun metadata(value: NotebookMetadata)
    @Query("DELETE FROM notebook_metadata WHERE `key` = :key") suspend fun deleteMetadata(key: String)
    @Insert suspend fun version(version: NotebookVersion)
    @Query("SELECT id, createdAt, reason FROM versions WHERE noteId = :id ORDER BY createdAt DESC, id DESC")
    suspend fun versions(id: String): List<NotebookVersionSummary>
    @Query("SELECT * FROM versions WHERE id = :id") suspend fun version(id: String): NotebookVersion?
    @Query("SELECT rowid AS position, snapshot AS json FROM versions WHERE rowid > :after ORDER BY rowid LIMIT :limit")
    suspend fun versionAttachmentRows(after: Long, limit: Int): List<NotebookAttachmentReferenceRow>
    @Query("DELETE FROM versions WHERE noteId = :id") suspend fun deleteVersions(id: String)
}

private val NotebookAttachmentMarkup = Regex("!?\\[[^]]*]\\(notepad:[^)]+\\)")
private val NotebookPreviewMarkup = Regex("(?m)^#{1,6} |\\*\\*|^- \\[[ xX]] ")

private fun NotepadEntry.previewText(): String {
    val sourceText = if (source == "notebook-ai") text.substringBefore("\n\n来源笔记：\n") else text
    val body = sourceText.replace(NotebookAttachmentMarkup, "").trim()
        .ifBlank { transcripts.values.firstOrNull { it.isNotBlank() }.orEmpty() }
    return body.replace(NotebookPreviewMarkup, "").trim().take(180)
}

internal fun NotepadEntry.toNotebookNote(): NotebookNote = NotebookNote(
    id, title, text, previewText(),
    createdAt, updatedAt, folderId, pinned, deletedAt, revision,
    JSONArray(attachments).toString(), attachments.size,
    attachments.firstOrNull { it.substringAfterLast('.').lowercase() in setOf("jpg", "jpeg", "png", "webp", "gif") },
    draft, source, JSONObject(transcripts).toString(), JSONArray(transcriptsInText.toList()).toString(),
    onDeviceOnly,
)

internal fun NotebookNote.entry(): NotepadEntry = NotepadEntry(id, createdAt, text,
    jsonStrings(attachments), draft, source, JSONObject(transcripts).let { json ->
        json.keys().asSequence().associateWith { json.getString(it) }
    }, jsonStrings(transcriptsInText).toSet(), title, updatedAt, folderId, pinned, deletedAt, revision, onDeviceOnly)

internal fun NotepadEntry.notebookJson(): String = JSONObject().put("id", id).put("createdAt", createdAt)
    .put("text", text).put("title", title).put("updatedAt", updatedAt).put("folderId", folderId)
    .put("pinned", pinned).put("deletedAt", deletedAt).put("revision", revision).put("draft", draft).put("source", source)
    .put("onDeviceOnly", onDeviceOnly ?: JSONObject.NULL)
    .put("attachments", JSONArray(attachments)).put("transcripts", JSONObject(transcripts))
    .put("transcriptsInText", JSONArray(transcriptsInText.toList())).toString()

internal fun notebookEntry(json: String): NotepadEntry = JSONObject(json).let { row ->
    NotepadEntry(row.getString("id"), row.getLong("createdAt"), row.getString("text"),
        jsonStrings(row.optJSONArray("attachments")?.toString() ?: "[]"), row.optString("draft"), row.optString("source"),
        (row.optJSONObject("transcripts") ?: JSONObject()).let { obj -> obj.keys().asSequence().associateWith { obj.getString(it) } },
        jsonStrings(row.optJSONArray("transcriptsInText")?.toString() ?: "[]").toSet(), row.optString("title"),
        row.optLong("updatedAt", row.getLong("createdAt")), row.optString("folderId").takeIf { it.isNotBlank() && it != "null" },
        row.optBoolean("pinned"), if (row.isNull("deletedAt")) null else row.getLong("deletedAt"), row.optLong("revision"),
        if (row.has("onDeviceOnly")) row.opt("onDeviceOnly") as? Boolean else notebookOriginDefault(row.getString("id"), row.optString("source")))
}

private fun jsonStrings(raw: String): List<String> = JSONArray(raw).let { array ->
    (0 until array.length()).map { array.getString(it) }
}

fun NotepadEntry.displayTitle(): String = title.ifBlank {
    text.lineSequence().firstOrNull { it.isNotBlank() && "(notepad:" !in it }?.trim()
        ?.removePrefix("# ")?.removePrefix("- [ ] ")?.removePrefix("- [x] ")?.take(80)
        .orEmpty()
}.ifBlank { if (attachments.isNotEmpty()) "附件笔记" else "新笔记" }
