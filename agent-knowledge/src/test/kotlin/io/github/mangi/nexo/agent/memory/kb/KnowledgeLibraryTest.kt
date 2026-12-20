package io.github.mangi.nexo.agent.memory.kb

import android.app.Application
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.mangi.nexo.storage.DriverBackedStore
import io.github.mangi.nexo.agent.memory.MemoryEmbeddingProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Database(
    entities = [KbDocumentEntity::class, KbChunkEntity::class, KbTableEntity::class, KbTableRowEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class LibraryDatabase : RoomDatabase(), DriverBackedStore {
    abstract fun knowledge(): KnowledgeBaseDao
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class KnowledgeLibraryTest {
    @Test fun lexicalFallbackReplacementAndMicroTablePatches() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LibraryDatabase::class.java)
            .setDriver(BundledSQLiteDriver())
            .addCallback(object : RoomDatabase.Callback() {
                override fun onCreate(connection: androidx.sqlite.SQLiteConnection) {
                    KnowledgeFullText.install(connection)
                }
            }).build()
        val unavailable = object : MemoryEmbeddingProvider {
            override val modelId = "offline"
            override suspend fun embed(text: String): FloatArray = throw java.io.IOException("offline")
        }
        val library = object : KnowledgeLibrary<LibraryDatabase>(
            { db }, LibraryDatabase::knowledge, { it.lowercase().split(" ") }, { unavailable },
        ) {}
        try {
            val initial = library.ingestMarkdown(app, "Notes", "first marker", "file")
            assertEquals(initial.id, library.search(app, "marker").single().documentId)
            val updated = library.ingestMarkdown(app, "Notes", "replacement", "file", existingId = initial.id)
            assertEquals(initial.createdAt, updated.createdAt)
            assertTrue(library.search(app, "marker").isEmpty())
            assertEquals(updated.id, library.search(app, "replacement").single().documentId)
            val table = library.createTable(app, "items", "", listOf("name", "state"))
            val row = library.upsertRow(app, table.id, mapOf("name" to "alpha", "state" to "new"))
            val changed = library.upsertRow(app, table.id, mapOf("state" to "done"), row.id)
            assertEquals(mapOf("name" to "alpha", "state" to "done"), library.parseRowValues(changed))
            library.deleteDocument(app, updated.id)
            assertTrue(db.knowledge().chunksForDocument(updated.id).isEmpty())
        } finally {
            db.close()
        }
    }
}
