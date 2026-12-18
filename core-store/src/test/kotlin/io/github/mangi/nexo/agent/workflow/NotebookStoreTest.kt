package io.github.mangi.nexo.agent.workflow

import android.app.Application
import androidx.room.Room
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@androidx.room.Database(
    entities = [NotebookNote::class, NotebookFolder::class, NotebookVersion::class, NotebookMetadata::class],
    version = 1,
    exportSchema = false,
)
internal abstract class NotebookTestDatabase : androidx.room.RoomDatabase() {
    abstract fun notebook(): NotebookDao
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, shadows = [PosixAtomicFileRename::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NotebookStoreTest {
    private val app get() = RuntimeEnvironment.getApplication() as Application
    private lateinit var db: NotebookTestDatabase
    private lateinit var repo: NotebookStore
    private var now = 1_800_000_000_000L
    @Before fun setup() {
        File(app.filesDir, "independent-notepad").deleteRecursively()
        File(app.filesDir, "workflow-state").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(app, NotebookTestDatabase::class.java).build()
        repo = openStore()
    }
    @After fun close() { db.close() }

    private fun openStore() = object : NotebookStore(app, db, db.notebook(), { now++ }) {
        override suspend fun <T> withBackupLock(block: suspend () -> T) = block()
        override suspend fun meetingOrigin(room: String, text: String): Boolean? = error("Unexpected meeting")
        override suspend fun onSaved(id: String) = error("Unexpected automation")
        override fun repairRecording(file: File): Long = error("Unexpected recording")
    }

    @Test fun concurrentEditDuringAutomaticOrganizationIsNeverOverwritten() = runBlocking {
        val original = repo.save(note("one", "原笔记")).entry
        repo.rememberEditor(null)
        val changed = original.copy(text = "新内容", revision = original.revision + 1)
        repo.applyAutoPlan(original, NotebookAutoPlan("旧摘要", true, emptyList()), null, null) {
            db.notebook().update(changed.toNotebookNote())
            NotebookAutoResult("旧摘要", emptyList())
        }
        assertEquals(changed, repo.read(original.id))
        assertNull(repo.autoResult(original.id, changed.revision).first())
        assertTrue(repo.folders().first().isEmpty())
    }

    @Test fun staleAutomationDoesNotRunAnyReminderEffects() = runBlocking {
        val before = repo.save(note("one", "原笔记")).entry
        val after = repo.save(before.copy(text = "新版笔记")).entry
        repo.rememberEditor(null)
        repo.applyAutoPlan(before, NotebookAutoPlan("已过时", true, emptyList()), null, null) {
            error("stale plan must not schedule reminders")
        }
        assertEquals(after, repo.read(before.id))
        assertTrue(repo.folders().first().isEmpty())
    }

    @Test fun migrationRetainsEveryFieldAndAttachmentAndIsIdempotent() = runBlocking {
        val oldStore = IndependentNotepadStore(app)
        val audio = oldStore.saveAudio(byteArrayOf(1, 2, 3))
        val old = NotepadEntry("old", 1234, "正文与转写", listOf(audio), "整理草稿", "legacy:chat:3",
            mapOf(audio to "转写"), setOf(audio))
        oldStore.save(0, listOf(old))
        val original = File(app.filesDir, "independent-notepad/entries.json").readBytes()
        repo.initialize(); repo.initialize()
        assertEquals(old.copy(revision = 1), repo.read("old"))
        assertEquals(1, repo.summaries("all", "", 60).first().size)
        assertTrue(oldStore.attachment(audio).readBytes().contentEquals(byteArrayOf(1, 2, 3)))
        assertTrue(File(app.filesDir, "independent-notepad/entries.json").readBytes().contentEquals(original))
        val backup = File(app.filesDir, "independent-notepad").listFiles()!!.single { it.name.startsWith("entries-before-notebook-") }
        assertTrue(backup.readBytes().contentEquals(original))
    }

    @Test fun unsupportedMigrationNeverMarksImportCompleteOrReplacesOriginal() = runBlocking {
        val original = File(app.filesDir, "independent-notepad/entries.json").apply { parentFile!!.mkdirs(); writeText("{\"version\":999}") }
        assertNotNull(runCatching { repo.initialize() }.exceptionOrNull())
        assertEquals("{\"version\":999}", original.readText())
        assertNull(db.notebook().metadata("legacy_import_v1"))
        assertTrue(db.notebook().allNotes().isEmpty())
    }

    @Test fun migrationRepairsTruncatedBackupAndKeepsOriginal() = runBlocking {
        val store = IndependentNotepadStore(app)
        val legacy = note("old", "migration data")
        store.save(0, listOf(legacy))
        val original = File(app.filesDir, "independent-notepad/entries.json")
        val bytes = original.readBytes()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val backup = File(original.parentFile, "entries-before-notebook-$hash.json")
        backup.writeBytes(bytes.copyOf(3))

        repo.initialize()
        repo.initialize()
        assertEquals(legacy.copy(revision = 1), repo.read(legacy.id))
        assertArrayEquals(bytes, original.readBytes())
        assertArrayEquals(bytes, backup.readBytes())
    }

    @Test fun concurrentUpdatePreservesBothVersionsInsteadOfOverwriting() = runBlocking {
        repo.initialize()
        val first = repo.save(note("one", "original")).entry
        val changed = repo.save(first.copy(text = "newer content")).entry
        val stale = repo.save(first.copy(text = "other editor content"))
        assertTrue(stale.conflictCopy)
        assertNotEquals(first.id, stale.entry.id)
        assertEquals(changed, repo.read(first.id))
        assertEquals("other editor content", repo.read(stale.entry.id)?.text)
        assertEquals(2, repo.summaries("all", "", 60).first().size)
    }

    @Test fun unchangedSaveDoesNotIncrementRevisionAndTrashCannotBeOverwrittenByAStaleEditor() = runBlocking {
        repo.initialize()
        val first = repo.save(note("one", "original")).entry
        assertEquals(first, repo.save(first).entry)
        repo.mutate(setOf(first.id), "trash")
        val stale = repo.save(first.copy(text = "unsaved changes"))
        assertTrue(stale.conflictCopy)
        assertNotNull(repo.read(first.id)?.deletedAt)
        assertNull(stale.entry.deletedAt)
    }

    @Test fun folderSearchPagingAndTrashRemainConsistent() = runBlocking {
        repo.initialize()
        val folder = repo.createFolder("项目想法")
        repeat(1000) { index -> db.notebook().insert(note("n$index", "正文 $index").copy(title = "标题 $index",
            revision = 1, folderId = if (index % 2 == 0) folder.id else null).toNotebookNote()) }
        assertEquals(60, repo.summaries("all", "", 60).first().size)
        assertEquals(120, repo.summaries("all", "", 120).first().size)
        assertEquals(500, repo.summaries(folder.id, "", 1000).first().size)
        assertEquals(500, repo.summaries("unfiled", "", 1000).first().size)
        assertEquals("n999", repo.summaries("all", "正文 999", 60).first().single().id)
        repo.mutate(setOf("n999"), "pin")
        assertEquals("n999", repo.summaries("all", "", 60).first().first().id)
        repo.mutate(setOf("n999"), "move", folder.id)
        repo.mutate(setOf("n999"), "trash")
        assertEquals("n999", repo.summaries("trash", "", 60).first().single().id)
        repo.mutate(setOf("n999"), "restore")
        assertEquals(folder.id, repo.read("n999")?.folderId)
        assertTrue(repo.summaries("trash", "", 60).first().isEmpty())
    }

    @Test fun retainedHistoryRestoresBodyAndAttachmentReferences() = runBlocking {
        repo.initialize()
        val audio = repo.saveAudio(byteArrayOf(1))
        val first = repo.save(note("one", "original").copy(attachments = listOf(audio))).entry
        val changed = repo.save(first.copy(text = "AI result", attachments = emptyList()), true, "应用 AI 结果前").entry
        val version = repo.versions(first.id).single()
        assertEquals("original", notebookEntry(db.notebook().version(version.id)!!.snapshot).text)
        val restored = repo.restoreVersion(first.id, version.id, changed.revision).entry
        assertEquals(first.text, restored.text)
        assertEquals(first.attachments, restored.attachments)
        assertEquals(2, repo.versions(first.id).size)
        assertTrue(repo.attachment(audio).exists())
    }

    @Test fun legacyImportIsPreviewedDeduplicatedAndLeavesSourcesIntact() = runBlocking {
        repo.initialize()
        val source = File(app.filesDir, "workflow-state/chat.json").apply {
            parentFile!!.mkdirs(); writeText("""{"scope_id":"chat","notepad":{"revision":3,"created_at":123,"content":"private note"}}""")
        }
        val candidates = repo.legacyPreview()
        assertEquals(1, candidates.size)
        assertTrue(repo.summaries("all", "", 60).first().isEmpty())
        repo.importLegacy(candidates); repo.importLegacy(candidates)
        assertEquals(1, repo.summaries("all", "", 60).first().size)
        assertTrue(repo.legacyPreview().isEmpty())
        assertTrue(source.exists())
    }

    @Test fun lastEditorSurvivesRecreationAndExcludedTrashedNotes() = runBlocking {
        repo.initialize()
        val saved = repo.save(note("one", "recover me")).entry
        val reopened = openStore()
        assertEquals(saved, reopened.lastEditor())
        repo.mutate(setOf(saved.id), "trash")
        assertNull(reopened.lastEditor())
        repo.rememberEditor(null)
        assertNull(reopened.lastEditor())
    }

    @Test fun attachmentPathsAreValidatedAndActiveNotesCannotBePermanentlyRemoved() = runBlocking {
        repo.initialize()
        assertNotNull(runCatching { repo.save(note("one", "text").copy(attachments = listOf("../secret"))) }.exceptionOrNull())
        val saved = repo.save(note("one", "text")).entry
        assertNotNull(runCatching { repo.mutate(setOf(saved.id), "purge") }.exceptionOrNull())
        assertEquals(saved, repo.read(saved.id))
    }

    @Test fun cleanupKeepsEveryReferencedAttachmentAndOnlyDeletesOldOrphans() = runBlocking {
        val store = IndependentNotepadStore(app)
        val legacy = store.saveAudio(byteArrayOf(1))
        store.save(0, listOf(note("legacy", "old").copy(attachments = listOf(legacy))))
        repo.initialize()
        // Only the original JSON still references this attachment after the migrated row is purged.
        repo.mutate(setOf("legacy"), "trash")
        val current = repo.saveAudio(byteArrayOf(2))
        repo.save(note("current", "live").copy(attachments = listOf(current)))
        val historical = repo.saveAudio(byteArrayOf(3))
        val first = repo.save(note("history", "earlier").copy(attachments = listOf(historical))).entry
        repo.save(first.copy(attachments = emptyList()), retainVersion = true)
        val recordingFiles = NotebookRecordingFiles(app)
        val recording = recordingFiles.create(null, null)
        recordingFiles.audio(recording).writeBytes(byteArrayOf(4))
        val orphan = repo.saveAudio(byteArrayOf(5))
        val recent = repo.saveAudio(byteArrayOf(6))
        val referenced = listOf(legacy, current, historical, recording.audioName)
        for (name in referenced + orphan) assertTrue(repo.attachment(name).setLastModified(now - 2 * 86_400_000L))
        assertTrue(repo.attachment(recent).setLastModified(now))

        repo.mutate(setOf("legacy"), "purge")
        for (name in referenced + recent) assertTrue(name, repo.attachment(name).isFile)
        assertFalse(repo.attachment(orphan).exists())
    }

    private fun note(id: String, text: String) = NotepadEntry(id, 1234, text)
}
