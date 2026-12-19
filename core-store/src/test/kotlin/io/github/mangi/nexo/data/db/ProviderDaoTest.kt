package io.github.mangi.nexo.data.db

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Database(entities = [ProviderEntity::class, ProviderModelEntity::class], version = 1, exportSchema = false)
internal abstract class ProviderTestDatabase : RoomDatabase() {
    abstract fun providerDao(): ProviderDao
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProviderDaoTest {
    private lateinit var database: ProviderTestDatabase
    private val dao get() = database.providerDao()
    private val first = seed("a", "shared")
    private val second = seed("b", "own")

    @Before fun open() = runBlocking {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ProviderTestDatabase::class.java).build()
        dao.replaceAll(listOf(first, second))
    }

    @After fun close() {
        if (::database.isInitialized) database.close()
    }

    @Test fun aForeignRowCollisionRollsBackDeletesInsertsAndProviderEdits() = runBlocking {
        val colliding = second.models.single().copy(id = "shared")
        val changed = second.provider.copy(name = "changed")
        val rows = listOf(colliding.copy(id = "fresh"), colliding)
        suspend fun rejection(write: suspend () -> Unit) {
            val error = runCatching { write() }.exceptionOrNull()
            assertTrue(error is SQLiteConstraintException)
            assertEquals(first.models, dao.models("a"))
            assertEquals(second.models, dao.models("b"))
            assertEquals(second.provider, dao.providerById("b")?.provider)
        }
        rejection { dao.replaceModels("b", rows) }
        rejection { dao.replaceProvider(changed, rows) }
        rejection { dao.updateConnection(changed, rows) }
        rejection { dao.insertProvidersWithModels(listOf(ProviderWithModelsSeed(changed, rows))) }
        rejection { dao.replaceAll(listOf(first, ProviderWithModelsSeed(changed, rows))) }
    }

    @Test fun sameProviderUpdatesAndFullReplaysRetainRealKeys() = runBlocking {
        val changed = second.models.single().copy(displayName = "changed")
        dao.replaceModels("b", listOf(changed))
        assertEquals(listOf(changed), dao.models("b"))
        dao.updateConnection(second.provider.copy(name = "new"), listOf(changed.copy(id = "extra", modelId = "extra")))
        assertEquals(setOf("own", "extra"), dao.models("b").map { it.id }.toSet())
        assertEquals("new", dao.providerById("b")?.provider?.name)
        repeat(2) { dao.replaceAll(listOf(first, second)) }
        assertEquals(first.models, dao.models("a"))
        assertEquals(second.models, dao.models("b"))
    }

    private fun seed(providerId: String, row: String): ProviderWithModelsSeed {
        val provider = ProviderEntity(
            id = providerId, name = providerId, type = "custom", baseUrl = "https://example.invalid",
            isEnabled = true, isBuiltIn = false, sortOrder = 0, systemPrompt = null,
            customHeadersJson = "[]", customBodyJson = "[]", createdAt = 1L, endpointMode = "",
            hostedWebSearchEnabled = false, anthropicVersion = "",
        )
        val model = ProviderModelEntity(
            id = row, providerId = providerId, modelId = "shared", displayName = "Shared",
            isEnabled = true, isBuiltIn = false, sortOrder = 0, ownedBy = null,
            contextWindow = null, contextWindowOverride = null,
            inputModalitiesJson = "[]", outputModalitiesJson = "[]", attachment = null, toolCall = null,
            reasoning = null, reasoningOverride = null, structuredOutput = null, supportsTemperature = null,
            customHeadersJson = "[]", customBodyJson = "[]", source = "manual", createdAt = 1L,
        )
        return ProviderWithModelsSeed(provider, listOf(model))
    }
}
