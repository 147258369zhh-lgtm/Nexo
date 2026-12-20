package io.github.mangi.nexo.data.repository

import java.io.File
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LegacyArtifactIndexTest {
    @get:Rule val temp = TemporaryFolder()
    private val hash = "a".repeat(64)

    @Test
    fun indexesOnlyPublishedNotesAndReferencedAttachmentsOnce() {
        val root = temp.newFolder("files")
        val snapshot = File(root, "workspace/notebook-export/$hash").apply { mkdirs() }
        val path = "notes/folder/${"b".repeat(64)}.md"
        File(snapshot, path).apply { checkNotNull(parentFile).mkdirs(); writeText("[file](../../legacy-files/photo.jpg) [db](../../legacy-files/notebook.db)") }
        File(snapshot, "legacy-files").mkdirs()
        File(snapshot, "legacy-files/photo.jpg").writeText("photo")
        File(snapshot, "legacy-files/notebook.db").writeText("database")
        File(snapshot, "legacy-files/unreferenced.jpg").writeText("other")
        val entries = JSONArray().put(JSONObject().put("type", "note").put("path", path))
            .put(JSONObject().put("type", "note").put("path", "../../secret.md"))
        File(snapshot, "index.json").writeText(JSONObject().put("version", 1).put("onDeviceOnly", true).put("notes", entries).toString())
        val found = LegacyArtifactIndex.discover(root, emptySet())
        assertEquals(setOf("photo.jpg", "${"b".repeat(64)}.md"), found.map { it.label }.toSet())
        assertTrue(found.all { it.kind == "local-note" && it.location == "device" && it.subjectId == null })
        assertEquals(found.map { it.id }, LegacyArtifactIndex.discover(root, emptySet()).map { it.id })
        assertTrue(LegacyArtifactIndex.discover(root, found.map { it.id }.toSet()).isEmpty())
    }

    @Test
    fun ignoresDeletedNotesAndInvalidManifests() {
        val root = temp.newFolder("deleted")
        val snapshot = File(root, "workspace/notebook-export/$hash").apply { mkdirs() }
        val path = "notes/folder/${"b".repeat(64)}.md"
        File(snapshot, path).apply { checkNotNull(parentFile).mkdirs(); writeText("deleted") }
        val entry = JSONObject().put("type", "note").put("path", path).put("deletedAt", 123)
        val index = File(snapshot, "index.json")
        index.writeText(JSONObject().put("version", 1).put("onDeviceOnly", true).put("notes", JSONArray().put(entry)).toString())
        assertTrue(LegacyArtifactIndex.discover(root, emptySet()).isEmpty())
        index.writeText("not json")
        assertTrue(LegacyArtifactIndex.discover(root, emptySet()).isEmpty())
    }

    @Test
    fun ignoresSymlinkedFiles() {
        val root = temp.newFolder("linked")
        val snapshot = File(root, "workspace/notebook-export/$hash").apply { mkdirs() }
        val target = temp.newFile("external.md").apply { writeText("private") }
        val path = "notes/folder/${"b".repeat(64)}.md"
        val link = File(snapshot, path).apply { checkNotNull(parentFile).mkdirs() }
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath())
        } catch (failure: Exception) {
            assumeNoException("symbolic links unavailable", failure)
        }
        File(snapshot, "index.json").writeText(JSONObject().put("version", 1).put("onDeviceOnly", true)
            .put("notes", JSONArray().put(JSONObject().put("type", "note").put("path", path))).toString())
        assertTrue(LegacyArtifactIndex.discover(root, emptySet()).isEmpty())
    }
}
