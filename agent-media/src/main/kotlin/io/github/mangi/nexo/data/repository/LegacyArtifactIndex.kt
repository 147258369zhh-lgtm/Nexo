package io.github.mangi.nexo.data.repository

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import org.json.JSONException
import org.json.JSONObject

/** Discovers files published by NotebookExport, without indexing its private metadata. */
internal object LegacyArtifactIndex {
    private val snapshotName = Regex("[0-9a-f]{64}")
    private val markdownPath = Regex("(?:independent/|legacy/)?(?:notes/[^/]+/[0-9a-f]{64}|versions/[0-9a-f]{64})\\.md|workflow/[0-9a-f]{64}/[0-9a-f]{64}\\.md")
    private val attachmentLink = Regex("\\((?:\\.\\./)+legacy-files/([\\w.-]+)\\)")

    fun discover(filesDir: File, existing: Set<String>): List<WorkspaceArtifact> {
        val root = File(filesDir, "workspace/notebook-export")
        if (!safeDirectory(filesDir, root)) return emptyList()
        val result = mutableListOf<WorkspaceArtifact>()
        val seen = existing.toMutableSet()
        root.listFiles()?.sortedBy { it.name }?.forEach { snapshot ->
            if (!snapshotName.matches(snapshot.name) || !safeDirectory(filesDir, snapshot)) return@forEach
            val index = File(snapshot, "index.json")
            if (!safeFile(filesDir, index)) return@forEach
            val manifest = try {
                JSONObject(index.readText(Charsets.UTF_8))
            } catch (_: IOException) {
                return@forEach
            } catch (_: JSONException) {
                return@forEach
            }
            if (manifest.optInt("version") != 1 || !manifest.optBoolean("onDeviceOnly")) return@forEach
            val notes = manifest.optJSONArray("notes") ?: return@forEach
            val deletedIds = (0 until notes.length()).mapNotNull { i ->
                notes.optJSONObject(i)?.takeIf { it.optString("type") == "note" && !it.isNull("deletedAt") }
                    ?.optString("id")?.takeIf { it.isNotBlank() }
            }.toSet()
            for (i in 0 until notes.length()) {
                val note = notes.optJSONObject(i) ?: continue
                if (!note.isNull("deletedAt") || note.optString("noteId") in deletedIds) continue
                val path = note.optString("path")
                val type = note.optString("type")
                if (!markdownPath.matches(path) || path.split('/').any { it == "." || it == ".." } ||
                    type !in setOf("note", "version", "workflow")) continue
                val markdown = File(snapshot, path)
                if (!safeFile(snapshot, markdown)) continue
                val text = try {
                    markdown.readText(Charsets.UTF_8)
                } catch (_: IOException) {
                    continue
                }
                add(result, seen, snapshot, markdown)
                attachmentLink.findAll(text).forEach attachment@{ match ->
                    val name = match.groupValues[1]
                    if (name.startsWith('.') || name == "..") return@attachment
                    val attachment = File(snapshot, "legacy-files/$name")
                    if (safeFile(snapshot, attachment) && !isMetadata(name)) add(result, seen, snapshot, attachment)
                }
            }
        }
        return result
    }

    private fun isMetadata(name: String): Boolean {
        val lower = name.lowercase()
        return lower == "entries.json" || lower == "entries.json.bak" ||
            lower == "notebook.db" || lower.startsWith("notebook.db-") ||
            Regex(".*\\.(db|sqlite|sqlite3)(-(wal|shm|journal))?$").matches(lower)
    }

    private fun add(result: MutableList<WorkspaceArtifact>, seen: MutableSet<String>, snapshot: File, file: File) {
        val relative = file.relativeTo(snapshot).invariantSeparatorsPath
        val digest = MessageDigest.getInstance("SHA-256").digest("${snapshot.name}/$relative".toByteArray())
            .joinToString("") { "%02x".format(it) }
        val id = "legacy_note_$digest"
        if (!seen.add(id)) return
        result.add(WorkspaceArtifact(
            id = id, runId = "legacy_notebook_${snapshot.name}", path = file.absoluteFile.invariantSeparatorsPath,
            label = file.name, kind = "local-note", createdAt = file.lastModified(),
            verifiedAt = file.lastModified(), location = "device", sizeBytes = file.length(),
        ))
    }

    private fun safeDirectory(base: File, file: File): Boolean = safePath(base, file) && file.isDirectory
    private fun safeFile(base: File, file: File): Boolean = safePath(base, file) && file.isFile

    private fun safePath(base: File, file: File): Boolean {
        val root = base.absoluteFile.toPath().normalize()
        val target = file.absoluteFile.toPath().normalize()
        if (!target.startsWith(root)) return false
        var current = root
        if (Files.isSymbolicLink(current)) return false
        for (part in root.relativize(target)) {
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) return false
        }
        return try {
            file.canonicalFile.toPath().startsWith(base.canonicalFile.toPath())
        } catch (_: IOException) {
            false
        }
    }
}
