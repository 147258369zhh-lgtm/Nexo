package io.github.mangi.nexo.storage

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Publish only verified snapshots. Room keeps v6 intact if any export step fails. */
object NotebookExport {
    private val names = listOf("notes", "folders", "versions", "notebook_metadata")

    internal fun export(context: Context, db: SQLiteConnection) {
        val records = JSONObject()
        names.forEach { name ->
            records.put(name, readRows(db.prepare("SELECT * FROM `$name` ORDER BY rowid")))
        }
        publish(context, records, File(context.filesDir, "independent-notepad"), includeWorkflow = true)
    }

    fun exportLegacyIfPresent(context: Context) {
        val legacy = File(context.filesDir, "independent-notepad")
        if (legacy.exists() || File(context.filesDir, "workflow-state").exists()) {
            publish(context, JSONObject(), legacy, includeWorkflow = true)
        }
    }

    fun exportRestored(context: Context, records: JSONObject, target: File) {
        listOf("notes", "versions", "independent", "legacy", "records.json", "index.json").forEach {
            check(!File(target, it).exists()) { "Notebook export destination already exists" }
        }
        renderExport(context, target, records, includeWorkflow = false)
    }

    private fun renderExport(context: Context, target: File, records: JSONObject, includeWorkflow: Boolean): Boolean {
        val index = JSONArray()
        render(target, records, index, "")
        val files = File(target, "legacy-files")
        if (files.exists()) {
            val independent = readIndependent(context, files)
            if (independent != null) {
                records.put("independent", independent)
                render(target, independent, index, "independent/")
            }
            val entries = File(files, "entries.json.bak").takeIf { it.isFile } ?: File(files, "entries.json")
            if (entries.isFile) {
                val json = JSONObject(entries.readText())
                check(json.getInt("version") == 1) { "Unsupported legacy notebook version" }
                render(target, JSONObject().put("notes", json.getJSONArray("entries")), index, "legacy/")
            }
        }
        if (includeWorkflow) exportWorkflow(context, target, records, index)
        if (index.length() == 0 && records.keys().asSequence().all { records.optJSONArray(it)?.length() == 0 } &&
            !files.exists()) return false
        writeFile(File(target, "records.json"), records.toString(2).toByteArray())
        val manifest = JSONObject().put("version", 1).put("onDeviceOnly", true).put("notes", index)
        writeFile(File(target, "index.json"), manifest.toString(2).toByteArray())
        return true
    }

    private fun publish(context: Context, records: JSONObject, source: File?, includeWorkflow: Boolean) {
        val root = File(context.filesDir, "workspace/notebook-export")
        check(root.isDirectory || root.mkdirs()) { "Cannot create notebook export directory" }
        val staging = File(root, ".pending-${UUID.randomUUID()}")
        check(staging.mkdir()) { "Cannot create notebook export staging directory" }
        try {
            if (source != null && source.exists()) {
                copyTree(source, File(staging, "legacy-files"), source.canonicalFile)
            }
            if (!renderExport(context, staging, records, includeWorkflow)) return
            val digest = treeHash(staging)
            val destination = File(root, digest)
            if (destination.exists()) {
                check(destination.isDirectory && treeHash(destination) == digest) { "Existing notebook export differs" }
            } else {
                check(staging.renameTo(destination)) { "Cannot publish notebook export" }
            }
        } finally {
            if (staging.exists()) check(staging.deleteRecursively()) { "Cannot remove notebook export staging directory" }
        }
    }

    private fun render(staging: File, records: JSONObject, index: JSONArray, prefix: String) {
        val folders = records.rows("folders").associateBy { it.getString("id") }
        val notes = records.rows("notes").associateBy { it.getString("id") }
        check(notes.size == (records.optJSONArray("notes")?.length() ?: 0)) { "Duplicate note id" }
        notes.forEach { (id, note) ->
            val folderId = if (note.isNull("folderId")) "" else note.getString("folderId")
            val name = folders[folderId]?.optString("name").orEmpty().ifBlank { "Unfiled" }
            val folder = safeName(name) + "-" + hash(folderId.toByteArray()).take(12)
            val path = "${prefix}notes/$folder/${hash(id.toByteArray())}.md"
            markdown(staging, path, note)
            index.put(JSONObject().put("id", id).put("path", path).put("folderId", folderId)
                .put("type", "note").put("onDeviceOnly", restricted(note)).put("deletedAt", note.opt("deletedAt")))
        }
        records.rows("versions").forEach { version ->
            val id = version.getString("id")
            val noteId = version.getString("noteId")
            val path = "${prefix}versions/${hash(id.toByteArray())}.md"
            val raw = version.getString("snapshot")
            val snapshot = try {
                JSONObject(raw).takeIf { it.has("text") }
            } catch (_: JSONException) {
                null // Older snapshots may contain plain text, retained verbatim below.
            } ?: JSONObject().put("text", raw).put("title", "Version $id")
            markdown(staging, path, snapshot)
            index.put(JSONObject().put("id", id).put("noteId", noteId).put("path", path)
                .put("type", "version").put("onDeviceOnly", restricted(snapshot) || restricted(notes[noteId])))
        }
    }

    private fun restricted(row: JSONObject?): Boolean = when (row?.opt("onDeviceOnly")) {
        false, 0, 0L -> false
        else -> true
    }

    private fun markdown(staging: File, path: String, note: JSONObject) {
        val title = note.optString("title").ifBlank { "Untitled" }.replace('\n', ' ')
        val text = note.getString("text").replace(Regex("""\(notepad:([\w.-]+)\)""")) { match ->
            val file = match.groupValues[1]
            val relative = "../".repeat(path.count { it == '/' })
            if (file == "." || file == "..") match.value else "(${relative}legacy-files/$file)"
        }
        writeFile(File(staging, path), "# $title\n\n$text\n".toByteArray())
    }

    private fun exportWorkflow(context: Context, staging: File, records: JSONObject, index: JSONArray) {
        val root = File(context.filesDir, "workflow-state")
        if (!root.isDirectory) return
        fun save(scope: String, entry: JSONObject, key: String) {
            val text = entry.optString("content", entry.optString("text"))
            if (text.isBlank()) return
            val path = "workflow/${hash(scope.toByteArray())}/${hash(key.toByteArray())}.md"
            markdown(staging, path, JSONObject().put("text", text).put("title", entry.optString("title", "Session")))
            index.put(JSONObject().put("path", path).put("id", key).put("scope", scope)
                .put("type", "workflow").put("onDeviceOnly", true))
            records.accumulate("workflowNotes", JSONObject().put("scope", scope).put("note", entry))
        }
        checkNotNull(root.listFiles()).filter { it.isFile && it.extension == "json" }.sortedBy { it.name }.forEach { file ->
            val state = try {
                JSONObject(file.readText())
            } catch (e: JSONException) {
                android.util.Log.w("NotebookExport", "Invalid workflow state, retained original file", e)
                return@forEach
            }
            val note = state.optJSONObject("notepad") ?: return@forEach
            save(state.optString("scope_id", file.nameWithoutExtension), note, file.name)
        }
        val revisions = File(root, "revisions")
        if (revisions.exists()) revisions.walkTopDown().filter {
            it.isFile && it.extension == "json" && it.parentFile?.name == "notepad"
        }.sortedBy { it.path }.forEach { file ->
            save(file.parentFile!!.parentFile!!.name, JSONObject(file.readText()), file.name)
        }
    }

    /** Never open the original legacy DB, even read-only SQLite may modify its sidecars. */
    private fun readIndependent(context: Context, files: File): JSONObject? {
        val source = File(files, "notebook.db")
        if (!source.isFile || source.length() == 0L) return null
        val temp = Files.createTempDirectory(context.cacheDir.toPath(), "notebook-").toFile()
        try {
            listOf("", "-wal", "-journal").forEach { suffix ->
                val file = File(files, "notebook.db$suffix")
                if (file.exists()) file.copyTo(File(temp, file.name))
            }
            val copy = File(temp, source.name)
            return SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                val result = JSONObject()
                names.forEach { name ->
                    val exists = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(name))
                        .use { it.moveToFirst() }
                    if (exists) result.put(name, readRows(db.rawQuery("SELECT * FROM `$name` ORDER BY rowid", null)))
                }
                result
            }
        } finally {
            check(temp.deleteRecursively()) { "Cannot remove notebook scratch copy" }
        }
    }

    private fun JSONObject.rows(name: String): List<JSONObject> {
        val array = optJSONArray(name) ?: return emptyList()
        return List(array.length()) { array.getJSONObject(it) }
    }

    private fun readRows(input: SQLiteStatement): JSONArray {
        val rows = JSONArray()
        input.use { cursor ->
            while (cursor.step()) {
                val row = JSONObject()
                for (column in 0 until cursor.getColumnCount()) {
                    val value: Any = when (cursor.getColumnType(column)) {
                        androidx.sqlite.SQLITE_DATA_NULL -> JSONObject.NULL
                        androidx.sqlite.SQLITE_DATA_INTEGER -> cursor.getLong(column)
                        androidx.sqlite.SQLITE_DATA_FLOAT -> cursor.getDouble(column)
                        androidx.sqlite.SQLITE_DATA_TEXT -> cursor.getText(column)
                        else -> android.util.Base64.encodeToString(cursor.getBlob(column), android.util.Base64.NO_WRAP)
                    }
                    row.put(cursor.getColumnName(column), value)
                }
                rows.put(row)
            }
        }
        return rows
    }

    private fun readRows(input: Cursor): JSONArray {
        val rows = JSONArray()
        input.use { cursor ->
            while (cursor.moveToNext()) {
                val row = JSONObject()
                for (column in 0 until cursor.columnCount) {
                    val value: Any = when (cursor.getType(column)) {
                        android.database.Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                        android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(column)
                        android.database.Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(column)
                        android.database.Cursor.FIELD_TYPE_STRING -> cursor.getString(column)
                        else -> android.util.Base64.encodeToString(cursor.getBlob(column), android.util.Base64.NO_WRAP)
                    }
                    row.put(cursor.getColumnName(column), value)
                }
                rows.put(row)
            }
        }
        return rows
    }

    private fun copyTree(source: File, destination: File, root: File) {
        check(!Files.isSymbolicLink(source.toPath()) && source.canonicalFile.toPath().startsWith(root.toPath())) { "Notebook file escapes source directory" }
        if (source.isDirectory) {
            check(destination.isDirectory || destination.mkdirs()) { "Cannot create export directory" }
            val children = checkNotNull(source.listFiles()) { "Cannot list notebook files" }
            children.sortedBy { it.name }.forEach { copyTree(it, File(destination, it.name), root) }
        } else {
            check(source.isFile) { "Cannot read notebook file" }
            check(destination.parentFile!!.isDirectory || destination.parentFile!!.mkdirs())
            source.inputStream().use { input ->
                destination.outputStream().use { output -> input.copyTo(output); output.fd.sync() }
            }
            check(source.length() == destination.length() && fileHash(source) == fileHash(destination)) { "Notebook file copy failed" }
        }
    }

    private fun writeFile(file: File, bytes: ByteArray) {
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        file.outputStream().use { it.write(bytes); it.fd.sync() }
        check(file.readBytes().contentEquals(bytes)) { "Notebook export verification failed" }
    }

    private fun treeHash(root: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        root.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(root).invariantSeparatorsPath }.forEach {
            digest.update(it.relativeTo(root).invariantSeparatorsPath.toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
            digest.update(fileHash(it).toByteArray(Charsets.US_ASCII))
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun fileHash(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun safeName(value: String): String = value.replace(Regex("[^\\p{L}\\p{N}._-]"), "_")
        .take(60).trim('.', '_').ifEmpty { "folder" }
}
