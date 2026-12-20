package io.github.mangi.nexo.data.db

import androidx.room.withTransaction
import io.github.mangi.nexo.application.conversation.ConversationSaveState
import io.github.mangi.nexo.application.conversation.forEachConversationPreview
import io.github.mangi.nexo.application.conversation.questionWindowRows
import io.github.mangi.nexo.application.conversation.readTranscript
import io.github.mangi.nexo.application.conversation.roleplayMessageContents
import io.github.mangi.nexo.application.conversation.writeConversationSnapshot
import io.github.mangi.nexo.application.conversation.ConversationQueuedMessages
import io.github.mangi.nexo.application.conversation.QueuedConversationMessage
import io.github.mangi.nexo.data.repository.ConversationAttachmentDrafts
import io.github.mangi.nexo.data.repository.ConversationAttachments
import io.github.mangi.nexo.application.conversation.ConversationBranchDraft
import io.github.mangi.nexo.data.repository.ConversationBranchGraph
import io.github.mangi.nexo.data.repository.ConversationSearchRepository
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Database(
    entities = [
        AgentTextChunkEntity::class,
        ConversationEntity::class,
        ConversationMessageEntity::class,
        ConversationContextCheckpointEntity::class,
        ConversationStateEntity::class,
        ConversationBranchEntity::class,
        ConversationMessageOriginEntity::class,
        ConversationBranchSetupEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
internal abstract class ConversationTestDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDaoTest {
    private lateinit var db: ConversationTestDatabase
    private lateinit var dao: ConversationDao

    @Before
    fun open() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            ConversationTestDatabase::class.java,
        ).build()
        dao = db.conversationDao()
        dao.insertConversations(listOf(ConversationEntity("c", "title", false, createdAt = 1, updatedAt = 2)))
    }

    @Test
    fun previewAndTranscriptPreserveChunkedFieldsAndWindowOverlap() = runBlocking {
        val large = "x".repeat(40_000)
        val role = """{"ignored":"$large","characterName":"角色","avatarPath":null}"""
        dao.insertConversations(listOf(ConversationEntity("c", "title", false, roleplayJson = role, createdAt = 1, updatedAt = 2)))
        val rows = (0..129).map { index ->
            ConversationMessageEntity(
                "m$index", "c", index, if (index == 0) "user" else "assistant",
                if (index == 129) large else "message-$index",
            )
        }
        dao.insertMessages(rows)
        db.withTransaction {
            var previews = 0
            dao.forEachConversationPreview(dao.conversationIndex()) { row, message, character ->
                assertEquals("c", row.id)
                assertEquals("m129", message?.id)
                assertEquals(large.take(256), message?.content)
                assertEquals("角色" to null, character)
                previews++
            }
            assertEquals(1, previews)
            assertEquals(rows.take(129), dao.questionWindowRows("c", "m0", -1))
            assertEquals(rows.drop(128), dao.questionWindowRows("c", "m0", 1))
            assertTrue(dao.questionWindowRows("c", "m1", 0).isEmpty())
            assertEquals(rows.map { it.id }, dao.readTranscript("c") { it.id })
            val byId = rows.associate { it.id to it.content }
            assertEquals(byId, dao.roleplayMessageContents("c", byId.keys))
            assertTrue(dao.roleplayMessageContents("other", byId.keys).isEmpty())
        }
    }

    @Test
    fun partialSnapshotProtectsUnknownConversationsAndRollsBackDeletionOnFailure() = runBlocking {
        class Header(override val isConversationLoaded: Boolean) : ConversationSaveState {
            override val title = "edited"
            override val updatedAt = 8L
            override val isPinned = true
        }
        dao.insertConversations(listOf(ConversationEntity("background", "generated", false, createdAt = 2, updatedAt = 3)))
        val unloaded = Header(false)
        db.withTransaction {
            dao.writeConversationSnapshot("absent", mapOf("c" to unloaded), emptyMap(), emptyList(), setOf("c"), {}) { _, _, _, _ ->
                error("should only update the header")
            }
        }
        assertEquals("c", dao.state()?.selectedConversationId)
        assertEquals("edited", dao.conversation("c")?.title)
        assertTrue(requireNotNull(dao.conversation("c")).isPinned)
        assertTrue(dao.conversationExists("background"))
        val interrupted = IllegalStateException("failed write")
        val failure = runCatching {
            db.withTransaction {
                dao.writeConversationSnapshot(null, mapOf("c" to Header(true)), mapOf("c" to unloaded), emptyList(), setOf("background"), {}) {
                        id, _, previous, createdAt ->
                    assertEquals("c", id)
                    assertNull(previous)
                    assertEquals(1L, createdAt)
                    assertTrue(!dao.conversationExists("background"))
                    throw interrupted
                }
            }
        }.exceptionOrNull()
        // Coroutines may copy an exception to recover the suspending caller's stack.
        assertEquals(interrupted.javaClass, failure?.javaClass)
        assertEquals(interrupted.message, failure?.message)
        assertSame(interrupted, generateSequence(failure) { it.cause }.last())
        assertTrue(dao.conversationExists("background"))
        assertEquals("c", dao.state()?.selectedConversationId)
    }

    @Test
    fun explicitConversationDeletionRemovesMessagesAndCheckpoint() = runBlocking {
        dao.insertMessages(listOf(ConversationMessageEntity("m-delete", "c", 0, "user", "hello")))
        dao.insertContextCheckpointRow(ConversationContextCheckpointEntity("c", "[]"))
        dao.deleteConversation("c")
        assertTrue(!dao.conversationExists("c"))
        assertTrue(dao.messageRowsPage("c", 10, 0).isEmpty())
        assertNull(dao.contextCheckpointRow("c"))
    }

    @Test fun snapshotWithoutDeletionEvidenceCannotDeleteBackgroundConversation() = runBlocking {
        class Header(override val isConversationLoaded: Boolean) : ConversationSaveState {
            override val title = "visible"
            override val updatedAt = 4L
            override val isPinned = false
        }
        dao.insertConversations(listOf(ConversationEntity("background-2", "job", false, createdAt = 2, updatedAt = 3)))
        db.withTransaction {
            dao.writeConversationSnapshot("visible", mapOf("visible" to Header(false)), emptyMap(), emptyList(), null, {}) { _, _, _, _ ->
                error("unloaded conversation should not be rewritten")
            }
        }
        assertTrue(dao.conversationExists("background-2"))
    }

    @Test fun queuedMessagesKeepChunkOrderAndOnlyValidPluginReceipts() = runBlocking {
        val drafts = ConversationAttachmentDrafts(RuntimeEnvironment.getApplication())
        try {
            val requestId = "4e48536a-e433-41e2-baae-dc3976019374"
            val item = QueuedConversationMessage(
                "q", "内容".repeat(270_000), ConversationAttachments(selectedSkillIds = listOf("skill")),
                true, setOf("plugin"), setOf(requestId, "invalid"),
            )
            val document = ConversationQueuedMessages.encode(listOf(item), drafts)
            ConversationQueuedMessages.write(dao, "c", document)
            val restored = ConversationQueuedMessages.read(dao, "c", drafts)
            assertEquals(listOf(item.copy(sourcePluginRequestIds = setOf(requestId))), restored)
            val empty = ConversationQueuedMessages.encode(emptyList(), drafts)
            assertNull(empty)
            ConversationQueuedMessages.write(dao, "c", empty)
            assertTrue(ConversationQueuedMessages.read(dao, "c", drafts).isEmpty())
            dao.insertTextChunk(AgentTextChunkEntity("conversations", "c", "queued_messages_v1", 1, "[]"))
            val failure = runCatching { ConversationQueuedMessages.read(dao, "c", drafts) }.exceptionOrNull()
            assertEquals("Queued message document is incomplete", failure?.message)
        } finally {
            drafts.close()
        }
    }

    @After
    fun close() {
        if (::db.isInitialized) db.close()
    }

    @Test
    fun partialSaveRetainsUnloadedHistoryAndOnlySurvivingOrigins() = runBlocking {
        val earlier = ConversationMessageEntity("m0", "c", 0, "user", "x".repeat(40_000))
        val previous = listOf(
            ConversationMessageEntity("m1", "c", 1, "assistant", "old"),
            ConversationMessageEntity("m2", "c", 2, "user", "deleted"),
        )
        dao.insertMessages(listOf(earlier) + previous)
        val origins = previous.map { ConversationMessageOriginEntity(it.id, "c", "original", it.id, it.sortIndex) }
        val branch = ConversationBranchEntity("c", "root", parentConversationId = "gone", createdAt = 1)
        db.withTransaction {
            dao.writeBranches(listOf(ConversationBranchDraft(branch, null, origins)), setOf("c"))
        }
        val updated = previous.first().copy(content = "new")
        db.withTransaction {
            dao.replaceMessageSuffix("c", 1, listOf(updated), 1, previous,
                equivalent = { a, b, _ -> a == b }, encode = { row, _ -> row }, onPhase = {})
        }
        assertEquals(listOf(earlier, updated), dao.messages())
        assertEquals(listOf(origins.first()), dao.messageOrigins("c"))
        assertNull(ConversationBranchGraph.collect(db, dao, "c", false).single().parentConversationId)
        val preview = ConversationBranchGraph.sourceExcerpt(db, dao, "c", "m1")
        assertEquals(640, preview.first().content.length)
        assertTrue(preview.all { it.imagesJson == "[]" })
    }

    @Test
    fun archivedSearchIsScopedAndFindsTextAcrossBufferBoundaries() = runBlocking {
        val text = "x".repeat(8190) + "跨块Search" + "y".repeat(40_000)
        dao.insertConversations(listOf(ConversationEntity("other", "second", false, createdAt = 1, updatedAt = 2)))
        dao.insertMessages(listOf(
            ConversationMessageEntity("m1", "c", 0, "user", text),
            ConversationMessageEntity("m2", "other", 0, "assistant", text),
        ))
        val search = ConversationSearchRepository(db, dao)
        assertEquals(setOf("c", "other"), search.search("跨块search", emptyList()))
        assertEquals(setOf("other"), search.searchArchivedIds("跨块search", listOf("other")))
        assertTrue(search.searchArchivedIds("跨块search", emptyList()).isEmpty())
        assertTrue(search.search("  ", emptyList()).isEmpty())
    }

    @Test
    fun equalLengthReplacementKeepsThePreviousTranscriptUntilJournalCatchesUp() = runBlocking {
        val original = "a".repeat(40_000)
        val changed = original.dropLast(1) + "b"
        dao.updateContextCheckpoint("c", original, original)
        val shared = requireNotNull(dao.contextCheckpointRow("c"))
        assertTrue(shared.historyJson.startsWith(ChunkedTextDao.REFERENCE_PREFIX))
        assertEquals("", shared.journalJson)

        dao.updateContextCheckpoint("c", changed, null)
        assertEquals(ConversationContextCheckpointEntity("c", changed, original), dao.contextCheckpoint("c"))

        dao.updateContextCheckpoint("c", null, changed)
        assertEquals(ConversationContextCheckpointEntity("c", changed, ""), dao.contextCheckpoint("c"))
        assertTrue(dao.textChunks("conversation_context_checkpoints", "c", "journal", 1, 0).isEmpty())
    }

    @Test
    fun failedMessageBatchRollsBackRowsAndChunks() {
        val first = ConversationMessageEntity("m1", "c", 0, "user", "x".repeat(40_000))
        val orphan = first.copy(id = "m2", conversationId = "missing")
        assertThrows(SQLiteConstraintException::class.java) {
            runBlocking { dao.insertMessages(listOf(first, orphan)) }
        }
        runBlocking {
            assertNull(dao.messageRow("c", first.id))
            for (message in listOf(first, orphan)) {
                assertTrue(dao.textChunks("conversation_messages", message.id, "content", 1, 0).isEmpty())
            }
        }
    }
}
