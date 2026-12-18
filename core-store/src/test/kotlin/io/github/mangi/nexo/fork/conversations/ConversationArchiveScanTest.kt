package io.github.mangi.nexo.fork.conversations

import io.github.mangi.nexo.agent.model.ConversationArchiveDecision
import io.github.mangi.nexo.agent.model.SemanticArchiveCategory
import android.app.Application
import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import io.github.mangi.nexo.data.db.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@Database(
    entities = [
        AgentTextChunkEntity::class, ConversationEntity::class, ConversationMessageEntity::class,
        ConversationContextCheckpointEntity::class, ConversationStateEntity::class,
        ConversationBranchEntity::class, ConversationMessageOriginEntity::class, ConversationBranchSetupEntity::class,
        ConversationFolderEntity::class, ConversationExtensionEntity::class, ConversationArchiveEventEntity::class,
        ConversationArchiveSettingsEntity::class, BranchSetupReceiptEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
internal abstract class ArchiveTestDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
    abstract fun conversationExtensionDao(): ConversationExtensionDao
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ConversationArchiveScanTest {
    private lateinit var context: Context

    private lateinit var db: ArchiveTestDatabase
    private val repository = object : ConversationOrganizationStore<ArchiveTestDatabase>(
        { db }, ArchiveTestDatabase::conversationExtensionDao,
    ) {}
    private var running: Set<String> = emptySet()

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, ArchiveTestDatabase::class.java).build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private val now = 30L * 86_400_000
    private val id = "candidate"

    private suspend fun scan(
        mode: SemanticArchiveMode = SemanticArchiveMode.AUTO,
        duringClassification: suspend () -> Unit,
    ): ConversationArchiveScanner.SemanticScanResult {
        db.conversationDao().insertConversationRow(
            ConversationEntity(id, "test", false, createdAt = 1, updatedAt = 1),
        )
        repository.ensureConversations(context, listOf(id), 1)
        SemanticArchiveSettingsStore.save(context, SemanticArchiveSettings(mode))
        val classifier = ConversationArchiveClassifier { _, _, _, _, _, _, _ ->
            duringClassification()
            ConversationArchiveDecision(SemanticArchiveCategory.EPHEMERAL, 1f, "done")
        }
        return ConversationArchiveScanner(db, db.conversationExtensionDao(), db.conversationDao(), classifier) {
            running
        }.scan(context, now, includeIdle = false)
    }

    private suspend fun verifySkipped(result: ConversationArchiveScanner.SemanticScanResult) {
        assertEquals(1, result.scannedCount)
        val dao = db.conversationExtensionDao()
        assertNull(requireNotNull(dao.extension(id)).archivedAt)
        assertEquals(emptyList<String>(), result.archivedIds)
        assertEquals(emptyList<SuggestedArchiveEntry>(), result.suggestions)
        assertEquals(emptyList<SuggestedArchiveEntry>(), SemanticArchiveSettingsStore.readSuggestions(context))
    }

    @Test
    fun newMessageDuringClassificationPreventsAutomaticArchive() = runBlocking(Dispatchers.IO) {
        verifySkipped(scan { repository.recordMessageActivity(context, id, now + 1) })
    }

    @Test
    fun protectionDuringClassificationPreventsAutomaticArchive() = runBlocking(Dispatchers.IO) {
        verifySkipped(scan { SemanticArchiveSettingsStore.setProtected(context, id, true) })
    }

    @Test
    fun protectionDuringClassificationDoesNotRepublishSuggestion() = runBlocking(Dispatchers.IO) {
        verifySkipped(scan(SemanticArchiveMode.SUGGEST_ONLY) {
            SemanticArchiveSettingsStore.setProtected(context, id, true)
        })
    }

    @Test
    fun disablingDuringClassificationPreventsAutomaticArchive() = runBlocking(Dispatchers.IO) {
        verifySkipped(scan { SemanticArchiveSettingsStore.save(context, SemanticArchiveSettings()) })
    }

    @Test
    fun unchangedCandidateArchivedOnce() = runBlocking(Dispatchers.IO) {
        val result = scan {}
        assertEquals(listOf(id), result.archivedIds)
        val dao = db.conversationExtensionDao()
        assertEquals(now, dao.extension(id)?.archivedAt)
    }

    @Test
    fun pinDuringClassificationPreventsAutomaticArchive() = runBlocking(Dispatchers.IO) {
        verifySkipped(scan { db.conversationDao().updateConversationTitle(id, "test", 1, isPinned = true) })
    }

    @Test
    fun newRunDuringClassificationPreventsAutomaticArchive() = runBlocking(Dispatchers.IO) {
        verifySkipped(scan { running = setOf(id) })
    }

    @Test
    fun suggestionIsVisibleUntilProtected() = runBlocking(Dispatchers.IO) {
        val result = scan(SemanticArchiveMode.SUGGEST_ONLY) {}
        assertEquals(id, result.suggestions.single().conversationId)
        assertEquals(result.suggestions, SemanticArchiveSettingsStore.readSuggestions(context))
        repository.protectConversation(context, id, true)
        assertEquals(emptyList<SuggestedArchiveEntry>(), SemanticArchiveSettingsStore.readSuggestions(context))
        assertEquals(true, db.conversationExtensionDao().extension(id)?.autoArchiveExempt)
    }

    @Test
    fun backgroundScanArchivesIdleOnlyOnceAndLeavesRunningConversationAlone() = runBlocking(Dispatchers.IO) {
        val ids = listOf("idle", "running")
        db.conversationDao().insertConversations(ids.map { ConversationEntity(it, it, false, createdAt = 1, updatedAt = 1) })
        repository.ensureConversations(context, ids, 1)
        val classifier = ConversationArchiveClassifier { _, _, _, _, _, _, _ -> error("Semantic archive disabled") }
        val scanner = ConversationArchiveScanner(db, db.conversationExtensionDao(), db.conversationDao(), classifier) {
            setOf("running")
        }
        repeat(2) { scanner.scan(context, now + 1, includeIdle = true) }
        val dao = db.conversationExtensionDao()
        assertEquals(IDLE_ARCHIVE_REASON, dao.extension("idle")?.archiveReason)
        assertNull(dao.extension("running")?.archivedAt)
        db.openHelper.readableDatabase.query(
            "SELECT conversation_id, is_automatic FROM conversation_archive_events",
        ).use { rows ->
            assertEquals(1, rows.count)
            assertEquals(true, rows.moveToFirst())
            assertEquals("idle", rows.getString(0))
            assertEquals(1, rows.getInt(1))
        }
    }

    @Test
    fun cancelledClassificationLeavesExistingSuggestionsAndScanStatusAlone() = runBlocking(Dispatchers.IO) {
        val previous = SuggestedArchiveEntry("old", "old", SemanticArchiveCategory.REFERENCE, 0.5f, "old", 42L)
        SemanticArchiveSettingsStore.saveSuggestions(context, listOf(previous))
        SemanticArchiveSettingsStore.recordScanStatus(context, "old", 42L)
        val cancelled = kotlinx.coroutines.CancellationException("stop scan")
        val failure = runCatching { scan { throw cancelled } }.exceptionOrNull()
        assertEquals(cancelled, failure)
        assertNull(db.conversationExtensionDao().extension(id)?.archivedAt)
        assertEquals(listOf(previous), SemanticArchiveSettingsStore.readSuggestions(context))
        assertEquals(42L to "old", SemanticArchiveSettingsStore.lastScanSummary(context))
    }
}
