package io.github.mangi.nexo.agent.memory

import android.app.Application
import io.github.mangi.nexo.agent.roleplay.RoleplayRunResolver
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.CharacterMemoryRepository
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RoleplayMemoryIsolationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val roleplayRoot get() = File(context.filesDir, "roleplay")

    @Before
    fun setUp() {
        DatabaseRegistry.deleteAllForTests(context)
        roleplayRoot.deleteRecursively()
        PersonaMarkdownStore.personaFile(context).delete()
        SettingsDataStore.init(context)
        runBlocking {
            SettingsDataStore.setMemoryEnabled(true)
            AgentMemoryRepository.resetForTests(context)
        }
    }

    @After
    fun tearDown() {
        roleplayRoot.deleteRecursively()
        PersonaMarkdownStore.personaFile(context).delete()
        DatabaseRegistry.closeAllForTests(context)
    }

    @Test
    fun inactiveRoleplayHasZeroOverheadAndCreatesNoRoleplayFiles() = runBlocking(Dispatchers.IO) {
        val resolved = RoleplayRunResolver.resolve(
            context = context,
            conversationId = "normal-chat-without-roleplay",
            contextWindow = 32_000,
            memoryEnabled = true,
        )
        assertNull(resolved)
        assertFalse("Roleplay directory must not be created when roleplay is inactive", roleplayRoot.exists())
    }

    @Test
    fun roleplayMemoryAndReal3LayerMemoryNeverBleedAcrossEachOther() = runBlocking(Dispatchers.IO) {
        val storyKey = CharacterMemoryRepository.storyKey("roleplay-conv-42")
        val fictionalFact = "银翼骑士团驻扎在霜火高塔第三层"
        val realFact = "生产环境服务器端口固定为 8443 并强制开启 TLS"

        // 1. Write fictional story memory into isolated roleplay storage
        val roleplaySnapshot = CharacterMemoryRepository.replaceAll(
            context = context,
            characterId = storyKey,
            content = "# 核心记忆\n$fictionalFact",
        )
        assertTrue(roleplaySnapshot.content.contains(fictionalFact))
        val expectedRoleplayFile = File(context.filesDir, "roleplay/$storyKey/memory/MEMORY.md")
        assertTrue(expectedRoleplayFile.isFile)

        // 2. Write real-world persona & core memory into 3-layer memory
        assertTrue(
            NexoMemoryWorkspace.savePersonaProfile(
                context,
                PersonaProfile(presetId = "concise", userCallName = "真实用户"),
            ),
        )
        val db = LearningDatabase.get(context)
        val repo = MemoryReviewRepository(db) { 1_750_000_000_000L }
        val realEntry = requireNotNull(
            repo.writeActive(
                scope = AgentMemoryScope.GLOBAL,
                layer = "core",
                topic = "生产端口约定",
                content = realFact,
                evidence = realFact,
                source = "conversation:prod/msg:1",
                origin = MemoryWriteOrigin.USER,
            ),
        )

        // 3. Assert 0 bleed: Roleplay memory never enters NexoCoreDatabase or TaskMemoryContextLoader
        assertEquals(listOf(realEntry.id), db.memoryDao().entries().map { it.id })
        assertTrue(repo.search(listOf(AgentMemoryScope.GLOBAL), "霜火高塔").isEmpty())
        val realContext = TaskMemoryContextLoader.build(
            context = context,
            scopes = listOf(AgentMemoryScope.GLOBAL),
            query = "霜火高塔 生产端口",
            contextWindow = 32_000,
        )
        assertTrue(realContext.coreContent.contains(realFact))
        assertFalse(realContext.coreContent.contains(fictionalFact))
        assertFalse(NexoMemoryWorkspace.persona(context).contains(fictionalFact))

        // 4. Assert 0 bleed in reverse: real 3-layer memory never enters roleplay memory
        val readRoleplay = CharacterMemoryRepository.read(context, storyKey, query = "8443")
        assertEquals(0, readRoleplay.matchedLines)
        assertFalse(CharacterMemoryRepository.snapshot(context, storyKey).content.contains(realFact))

        // 5. Discarding roleplay memory leaves all real 3-layer memories and PERSONA.md intact
        CharacterMemoryRepository.discard(context, storyKey)
        assertFalse(expectedRoleplayFile.exists())
        assertEquals(1, repo.active(listOf(AgentMemoryScope.GLOBAL)).size)
        assertTrue(PersonaMarkdownStore.personaFile(context).isFile)
    }
}
