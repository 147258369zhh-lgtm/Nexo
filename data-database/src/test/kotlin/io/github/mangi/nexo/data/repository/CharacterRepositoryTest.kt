package io.github.mangi.nexo.data.repository

import androidx.room.support.getSupportWrapper
import io.github.mangi.nexo.agent.roleplay.CharacterCardCodec
import io.github.mangi.nexo.agent.roleplay.UserPersona
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.storage.NexoCoreDatabase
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CharacterRepositoryTest {
    private val context = RuntimeEnvironment.getApplication()

    @After
    fun closeDatabaseBeforeRobolectricTeardown() = NexoCoreDatabase.closeForTests()

    @Before
    fun setUp() {
        NexoCoreDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        context.getSharedPreferences("nexo_roleplay", 0).edit().clear().commit()
        CharacterRepository.initialize(context)
    }

    @Test
    fun largeCardsPersonaAndConversationBindingsUseChunkedStorage() = runBlocking {
        val description = "山与海😀".repeat(30_000)
        val profile = CharacterRepository.create(CharacterCardCodec.create("角色").withEdits(description = description))
        CharacterRepository.savePersona(UserPersona("旅人", description))
        assertEquals(description, CharacterRepository.get(profile.id)?.card?.description)
        assertEquals(description, CharacterRepository.binding(profile.id).userDescription)
        val dao = NexoCoreDatabase.get(context).conversationDao()
        val row = ConversationEntity("session", "角色会话", false, roleplayJson = description,
            revisionsJson = description, createdAt = 1, updatedAt = 2)
        dao.insertConversations(listOf(row))
        assertEquals(description, dao.roleplayJson(row.id))
        assertEquals(description, dao.conversationEntities().single().revisionsJson)
        NexoCoreDatabase.get(context).getSupportWrapper().query(
            "SELECT card_json FROM roleplay_characters WHERE id = ?", arrayOf(profile.id),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertTrue(cursor.getString(0).startsWith("@nexo:chunks:v1:"))
        }
        val copy = CharacterRepository.duplicate(profile.id)
        assertEquals(description, copy.card.description)
        CharacterRepository.delete(profile.id)
        assertEquals(null, CharacterRepository.get(profile.id))
        assertEquals(listOf(copy.id), CharacterRepository.list().map { it.id })
        // 删除角色后已有会话及其角色快照仍然保留。
        assertEquals(description, dao.roleplayJson(row.id))
    }
}
