package io.github.mangi.nexo.data.repository

import androidx.room.Room
import androidx.room.Database
import androidx.room.RoomDatabase
import io.github.mangi.nexo.data.db.CharacterDao
import io.github.mangi.nexo.data.db.AgentTextChunkEntity
import io.github.mangi.nexo.data.db.CharacterEntity
import io.github.mangi.nexo.data.db.UserPersonaEntity
import io.github.mangi.nexo.agent.roleplay.CharacterCardFormat
import java.io.ByteArrayOutputStream
import io.github.mangi.nexo.agent.roleplay.CharacterCardCodec
import io.github.mangi.nexo.agent.roleplay.UserPersona
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Database(
    entities = [CharacterEntity::class, UserPersonaEntity::class, AgentTextChunkEntity::class],
    version = 1,
    exportSchema = false,
)
internal abstract class CharacterTestDatabase : RoomDatabase() {
    abstract fun characterDao(): CharacterDao
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CharacterLibraryTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var db: CharacterTestDatabase
    private val discarded = mutableListOf<String>()
    private val library = object : CharacterLibrary<CharacterTestDatabase>(
        { db }, CharacterTestDatabase::characterDao, { _, id -> discarded += id },
    ) {}

    @Before fun open() {
        db = Room.inMemoryDatabaseBuilder(context, CharacterTestDatabase::class.java).build()
        context.getSharedPreferences("nexo_roleplay", 0).edit().clear().commit()
        library.initialize(context)
    }

    @After fun close() = db.close()

    @Test fun importEditBindExportAndDeletePreserveExistingSnapshot() = runBlocking {
        val original = CharacterCardCodec.create("原角色").withEdits(description = "旧描述")
        val saved = library.import(CharacterCardCodec.encodeJson(original).byteInputStream())
        library.savePersona(UserPersona("旅人", "测试"))
        val snapshot = library.binding(saved.id)
        val edited = library.save(saved.copy(card = saved.card.withEdits(description = "新描述")))
        val bytes = ByteArrayOutputStream()
        library.export(edited.id, CharacterCardFormat.JSON, bytes)
        assertEquals("新描述", CharacterCardCodec.decodeBytes(bytes.toByteArray()).description)
        assertEquals("旅人", snapshot.userName)
        library.delete(saved.id)
        assertEquals(listOf(saved.id), discarded)
        assertEquals("旧描述", CharacterCardCodec.decodeJson(snapshot.cardSnapshotJson).description)
        assertTrue(library.list().isEmpty())
    }

    @Test
    fun concurrentFirstLoadCreatesOnlyOneDefaultCharacter() = runBlocking {
        val start = kotlinx.coroutines.CompletableDeferred<Unit>()
        val callers = List(12) {
            async(kotlinx.coroutines.Dispatchers.IO) {
                start.await()
                library.ensureDefaultCharacter()
            }
        }
        start.complete(Unit)
        callers.forEach { it.await() }
        assertEquals(listOf("小满"), library.list().map { it.card.name })
    }

    @Test
    fun defaultCharacterSeedsOnlyIntoEmptyLibraryAndNeverResurrects() = runBlocking {
        library.ensureDefaultCharacter()
        assertEquals(listOf("小满"), library.list().map { it.card.name })
        library.ensureDefaultCharacter()
        assertEquals(1, library.list().size)
        library.delete(library.list().single().id)
        library.ensureDefaultCharacter()
        assertEquals(emptyList<String>(), library.list().map { it.id })
        // 用户主动恢复时不受播种标记限制。
        library.createDefaultCharacter()
        assertEquals(listOf("小满"), library.list().map { it.card.name })
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun invalidAvatarDoesNotPartiallySaveEditedCard() = runBlocking {
        val profile = library.create(CharacterCardCodec.create("原角色"))
        var failed = false
        try {
            library.save(profile.copy(card = profile.card.withEdits(name = "修改后")), "不是图片".toByteArray())
        } catch (_: IllegalArgumentException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals("原角色", library.get(profile.id)?.card?.name)
    }
}
