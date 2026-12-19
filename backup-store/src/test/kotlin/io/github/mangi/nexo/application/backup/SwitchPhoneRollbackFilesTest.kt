package io.github.mangi.nexo.application.backup

import android.app.Application
import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.data.repository.NexoBackupJsonStreams
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SwitchPhoneRollbackFilesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var rollback: File
    private lateinit var journalFile: File
    private lateinit var live: File
    private var closed = false

    @Before
    fun prepare() {
        rollback = Files.createTempDirectory(context.dataDir.toPath(), "rollback").toFile()
        live = context.getDatabasePath("example.db")
        live.parentFile!!.mkdirs()
        live.writeText("live")
        val snapshot = File(rollback, "databases/example.db")
        snapshot.parentFile!!.mkdirs()
        snapshot.writeText("snapshot")
        val journal = SwitchPhoneRollbackFiles.RollbackJournal(
            listOf("example.db"), listOf("example.db"), emptyList(), emptyList(),
        )
        journalFile = File(rollback, SwitchPhoneRollbackFiles.ROLLBACK_JOURNAL_NAME)
        journalFile.writeText(NexoBackupJsonStreams.json.encodeToString(journal))
    }

    private fun restore() = SwitchPhoneRollbackFiles.rollbackFromJournal(
        context, rollback, journalFile, setOf("example.db"), SwitchPhoneArchive("approvals"), setOf("rollbackPrefs"),
    ) { closed = true }

    @Test
    fun damagedPreferencesAbortBeforeLiveDatabaseReplacement() {
        File(rollback, "prefs.json").writeText("[{")
        assertThrows(SerializationException::class.java) { restore() }
        assertFalse(closed)
        assertEquals("live", live.readText())
    }

    @Test
    fun invalidWalSnapshotAbortsBeforeLiveDatabaseReplacement() {
        assertTrue(File(rollback, "databases/example.db-wal").mkdir())
        assertThrows(IOException::class.java) { restore() }
        assertFalse(closed)
        assertEquals("live", live.readText())
    }

    @Test
    fun missingOrReplacedPreferenceFileBlocksNewRollbackBeforeAnyDatabaseChange() {
        val journal = SwitchPhoneRollbackFiles.capture(
            context, rollback, listOf("example.db"), listOf("rollbackPrefs"), emptyList(),
        )
        journalFile.writeText(NexoBackupJsonStreams.json.encodeToString(journal))
        live.writeText("changed after snapshot")
        val prefsFile = File(rollback, "prefs.json")
        assertTrue(prefsFile.delete())
        assertThrows(IOException::class.java) { restore() }
        prefsFile.writeText("[]")
        assertThrows(IOException::class.java) { restore() }
        prefsFile.writeText("""[{"name":"unrelated"}]""")
        assertThrows(IOException::class.java) { restore() }
        assertFalse(closed)
        assertEquals("changed after snapshot", live.readText())
    }

    @Test
    fun malformedOrDuplicateSnapshotsRejectLegacyReplayBeforeDatabaseChanges() {
        val file = File(rollback, "prefs.json")
        file.writeText("""[{"name":"rollbackPrefs","entries":{"k":{"type":"long"}}}]""")
        assertThrows(NexoBackupException::class.java) { restore() }
        file.writeText("""[{"name":"rollbackPrefs"},{"name":"rollbackPrefs"}]""")
        assertThrows(NexoBackupException::class.java) { restore() }
        file.writeText("""[{"name":"unrelated"}]""")
        assertThrows(IOException::class.java) { restore() }
        assertFalse(closed)
        assertEquals("live", live.readText())
    }

    @Test
    fun legacyDatabaseOnlyJournalCanBeReplayedAfterInterruption() {
        journalFile.writeText("""{"touchedDatabases":["example.db"],"originalDatabases":["example.db"],"resourceUnits":[],"originalResourceUnits":[]}""")
        restore()
        assertTrue(closed)
        assertEquals("snapshot", live.readText())
        live.writeText("interrupted")
        restore()
        assertEquals("snapshot", live.readText())
    }

    @Test
    fun rollbackRestoresPrivatePreferencesWhileExportScrubsApiKey() {
        val prefs = context.getSharedPreferences("rollbackPrefs", 0)
        val raw = """{"apiKey":"secret","mode":1}"""
        prefs.edit().putString("runtime", raw).putInt("attempts", 2).commit()
        val export = LogicalPreferences.dumpSharedPreferences(context, "rollbackPrefs", "runtime")
        assertFalse(export.entries.getValue("runtime").stringValue!!.contains("secret"))
        val journal = SwitchPhoneRollbackFiles.capture(
            context, rollback, emptyList(), listOf("rollbackPrefs"), emptyList(),
        )
        journalFile.writeText(NexoBackupJsonStreams.json.encodeToString(journal))
        prefs.edit().clear().putInt("attempts", 7).commit()
        restore()
        assertEquals(raw, prefs.getString("runtime", null))
        assertEquals(2, prefs.getInt("attempts", 0))
    }

    @Test
    fun missingWalAndTruncatedDatabaseAreRejectedBeforeClosingLiveData() {
        val wal = File(live.path + "-wal")
        wal.writeText("committed changes")
        val journal = SwitchPhoneRollbackFiles.capture(context, rollback, listOf("example.db"), emptyList(), emptyList())
        journalFile.writeText(NexoBackupJsonStreams.json.encodeToString(journal))
        live.writeText("new")
        val backupWal = File(rollback, "databases/example.db-wal")
        assertTrue(backupWal.delete())
        assertThrows(IOException::class.java) { restore() }
        backupWal.writeText("committed changes")
        File(rollback, "databases/example.db").writeText("li")
        assertThrows(IOException::class.java) { restore() }
        assertFalse(closed)
        assertEquals("new", live.readText())
    }

    @Test
    fun resourceTreesMustBeCompleteAndSurviveRepeatedJournalReplay() {
        val original = File(context.filesDir, "memory/book.txt").apply { parentFile!!.mkdirs(); writeText("original") }
        val snapshot = File(rollback, "files/memory/book.txt")
        val journal = SwitchPhoneRollbackFiles.capture(context, rollback, listOf("example.db"), emptyList(), listOf("memory"))
        journalFile.writeText(NexoBackupJsonStreams.json.encodeToString(journal))
        original.writeText("new")
        assertTrue(snapshot.delete())
        assertThrows(IOException::class.java) { restore() }
        assertFalse(closed)
        assertEquals("new", original.readText())
        snapshot.writeText("original")
        restore()
        assertEquals("original", original.readText())
        original.writeText("interrupted")
        restore()
        assertEquals("original", original.readText())
        assertEquals("original", snapshot.readText())
    }

    @Test
    fun legacyJournalCanResumeAfterAResourceWasAlreadyMovedBack() {
        val original = File(context.filesDir, "original").apply { writeText("intact") }
        val journal = SwitchPhoneRollbackFiles.RollbackJournal(emptyList(), emptyList(), listOf("original"), listOf("original"))
        journalFile.writeText(NexoBackupJsonStreams.json.encodeToString(journal))
        restore()
        assertEquals("intact", original.readText())
        assertTrue(original.delete())
        assertThrows(IOException::class.java) { restore() }
    }
}
