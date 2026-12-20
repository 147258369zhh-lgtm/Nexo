package io.github.mangi.nexo.data.repository

import androidx.room.support.getSupportWrapper
import android.content.Context
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.ConversationContextCheckpointEntity
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.db.NexoDatabase
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class NexoBackupStreamingTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        io.github.mangi.nexo.config.Prefs.initLocal(context)
        SettingsDataStore.init(context)
        ProviderRepository.init(context, testProviderApiKeyCipher())
        AgentMemoryRepository.init(context)
        AgentMemoryRepository.replaceAll("")
        runBlocking {
            SettingsDataStore.setSelection(null, null)
            SettingsDataStore.setOfficialModelCatalogRevision(0)
        }
    }

    @Test
    fun aBackupAboveTheOld64MiBLimitRoundTripsWithoutCollectingAllMessages() = runBlocking {
        val dao = NexoDatabase.get(context).conversationDao()
        dao.insertConversations(listOf(conversation("large")))
        val text = "首行😀\n\"\\\t" + "x".repeat(512 * 1024)
        repeat(132) { index ->
            dao.insertMessages(listOf(ConversationMessageEntity("message-$index", "large", index, "thinking", text)))
        }
        val file = File(context.cacheDir, "large-backup-test.json")
        try {
            val exported = file.outputStream().use { NexoBackupRepository.export(context, it) }
            assertTrue(file.length() > 64L * 1024L * 1024L)
            assertEquals(132, exported.messageCount)
            assertEquals(exported, file.inputStream().use { NexoBackupRepository.inspect(context, it) })
            dao.deleteConversations()

            val imported = file.inputStream().use { NexoBackupRepository.import(context, it) }

            assertEquals(exported, imported)
            assertEquals(132, dao.messageCount("large"))
            assertEquals(text, dao.messagesPage("large", 1, 0).single().content)
            assertEquals(text, dao.messagesPage("large", 1, 131).single().content)
            assertCleanStaging()
        } finally {
            file.delete()
        }
    }

    @Test
    fun reorderedLegacyFieldsAndUnknownValuesRemainReadable() = runBlocking {
        val bytes = """{
            "messages":[{"id":"m","conversationId":"c","sortIndex":0,"type":"user","content":"你好😀"}],
            "unknown":{"nested":[1,true,null,{"text":"忽略"}]},
            "conversations":[{"id":"c","title":"旧备份","thinkingEnabled":false,"createdAt":1,"updatedAt":2}],
            "exportedAt":0,"schemaVersion":1,"format":"nexo-backup"
        }""".toByteArray()

        val summary = NexoBackupRepository.import(context, ByteArrayInputStream(bytes))

        assertEquals(1, summary.conversationCount)
        assertEquals("你好😀", NexoDatabase.get(context).conversationDao().messages().single().content)
        assertCleanStaging()
    }

    @Test
    fun veryLargeMessageAndCheckpointFieldsArePreserved() = runBlocking {
        val dao = NexoDatabase.get(context).conversationDao()
        val text = "😀\n\"\\" + "x".repeat(17 * 1024 * 1024)
        val history = "[{\"role\":\"assistant\",\"content\":${Json.encodeToString(text)}}]"
        // Match storage-reference lengths while keeping genuinely different execution history.
        val journal = history.replaceRange(history.lastIndexOf('x'), history.lastIndexOf('x') + 1, "y")
        dao.insertConversations(listOf(conversation("large-field")))
        dao.insertMessages(listOf(ConversationMessageEntity("large-message", "large-field", 0, "thinking", text)))
        dao.insertContextCheckpoints(listOf(ConversationContextCheckpointEntity("large-field", history, journal)))
        val file = File(context.cacheDir, "large-field-backup-test.json")
        try {
            file.outputStream().use { NexoBackupRepository.export(context, it) }
            dao.deleteConversations()

            file.inputStream().use { NexoBackupRepository.import(context, it) }

            assertTrue(dao.messagesPage("large-field", 1, 0).single().content == text)
            val checkpoint = dao.contextCheckpoint("large-field")!!
            assertTrue(checkpoint.historyJson == history)
            assertTrue("Separate same-size journal must not be treated as duplicate", checkpoint.journalJson == journal)
            assertCleanStaging()
        } finally {
            file.delete()
        }
    }

    @Test
    fun malformedOrLateInvalidRecordsNeverReplaceExistingData() = runBlocking {
        val dao = NexoDatabase.get(context).conversationDao()
        dao.insertConversations(listOf(conversation("original")))
        AgentMemoryRepository.replaceAll("原记忆")
        val document = NexoBackupDocument(exportedAt = 0, memoryMd = "新记忆",
            conversations = listOf(conversation("new")),
            messages = listOf(
                ConversationMessageEntity("valid", "new", 0, "user", "有效"),
                ConversationMessageEntity("orphan", "missing", 1, "user", "无所属会话"),
            ),
        )
        val encoded = Json.encodeToString(document)
        val invalid = listOf(encoded, encoded.dropLast(2), "$encoded {}",
            """{"exportedAt":0}""", """{"format":"unknown","exportedAt":0}""",
            """{"format":"nexo-backup","format":"other","exportedAt":0}""")
        for (source in invalid) {
            var rejected = false
            try {
                NexoBackupRepository.import(context, ByteArrayInputStream(source.toByteArray()))
            } catch (_: NexoBackupException) { rejected = true }
            assertTrue(rejected)
            assertEquals(listOf("original"), dao.conversationEntities().map { it.id })
            assertEquals("原记忆", AgentMemoryRepository.snapshot().content)
            assertCleanStaging()
        }
    }

    @Test
    fun aLateExportReadFailureLeavesTheDestinationUntouchedAndRemovesStaging() = runBlocking {
        val dao = NexoDatabase.get(context).conversationDao()
        dao.insertConversations(listOf(conversation("broken")))
        dao.insertMessages(listOf(ConversationMessageEntity("broken-message", "broken", 0, "user", "x".repeat(40_000))))
        NexoDatabase.get(context).getSupportWrapper().execSQL(
            "DELETE FROM agent_text_chunks WHERE owner_table = 'conversation_messages' AND chunk_index = 0",
        )
        val output = ByteArrayOutputStream()
        var failed = false
        try { NexoBackupRepository.export(context, output) } catch (_: IllegalStateException) { failed = true }
        assertTrue(failed)
        assertEquals(0, output.size())
        assertCleanStaging()
    }

    @Test
    fun outputIoFailuresCleanStagingAndKeepDatabaseContents() = runBlocking {
        val dao = NexoDatabase.get(context).conversationDao()
        dao.insertConversations(listOf(conversation("existing")))
        val output = object : OutputStream() {
            override fun write(value: Int) { throw IOException("private-output-path") }
        }
        var failed = false
        try { NexoBackupRepository.export(context, output) } catch (_: IOException) { failed = true }
        assertTrue(failed)
        assertEquals(listOf("existing"), dao.conversationEntities().map { it.id })
        assertCleanStaging()
    }

    private fun conversation(id: String) = ConversationEntity(id, id, false, createdAt = 1, updatedAt = 2)

    private fun assertCleanStaging() {
        assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("nexo_backup_") })
    }
}
