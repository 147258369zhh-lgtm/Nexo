package io.github.mangi.nexo.agent.roleplay

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.data.model.CharacterMemoryIsolationMode
import io.github.mangi.nexo.data.model.UserPersona
import io.github.mangi.nexo.data.model.UserPersonaProfile
import io.github.mangi.nexo.data.repository.CharacterMemoryRepository
import io.github.mangi.nexo.data.repository.CharacterPreferencesStore
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CharacterMemoryToolsAndInjectionTest {
    private val context = RuntimeEnvironment.getApplication()
    private val testKey = "test_char_memory_unit"

    @Before
    fun setUp() {
        context.getSharedPreferences("nexo_character_prefs", 0).edit().clear().commit()
        CharacterMemoryRepository.discard(context, testKey)
    }

    @Test
    fun characterMemorySchemasAreSelfContainedAndMatchExecute() = runBlocking {
        val schemas = JSONArray().also { CharacterMemoryTools.appendSchemas(it) }
        assertEquals(2, schemas.length())
        val readFn = schemas.getJSONObject(0).getJSONObject("function")
        val writeFn = schemas.getJSONObject(1).getJSONObject("function")
        assertEquals(CharacterMemoryTools.GET, readFn.getString("name"))
        assertEquals(CharacterMemoryTools.WRITE, writeFn.getString("name"))

        val writeProps = writeFn.getJSONObject("parameters").getJSONObject("properties")
        assertTrue(writeProps.has("mode"))
        assertTrue(writeProps.has("content"))
        assertTrue(writeProps.has("revision"))
        assertTrue(writeProps.has("start_line"))
        assertTrue(writeProps.has("end_line"))
        assertFalse(writeProps.has("scope"))
        assertFalse(writeProps.has("evidence"))

        val tools = CharacterMemoryTools(context, testKey) { true }

        // Mode: append without revision (uses safe default current revision)
        val appendRes = JSONObject(
            tools.execute(
                AgentToolProtocol.ToolCall(
                    id = "c1",
                    name = CharacterMemoryTools.WRITE,
                    argumentsJson = JSONObject()
                        .put("mode", "append")
                        .put("content", "我们在海边灯塔见面了。")
                        .toString(),
                ),
            ).content,
        )
        assertTrue(appendRes.getBoolean("ok"))

        // Mode: replace_section on core layer
        val replaceSectionRes = JSONObject(
            tools.execute(
                AgentToolProtocol.ToolCall(
                    id = "c2",
                    name = CharacterMemoryTools.WRITE,
                    argumentsJson = JSONObject()
                        .put("mode", "replace_section")
                        .put("layer", "core")
                        .put("content", "约定周末去天文台看流星。")
                        .toString(),
                ),
            ).content,
        )
        assertTrue(replaceSectionRes.getBoolean("ok"))
        val rev = replaceSectionRes.getString("revision")

        // Mode: read
        val getRes = JSONObject(
            tools.execute(
                AgentToolProtocol.ToolCall(
                    id = "c3",
                    name = CharacterMemoryTools.GET,
                    argumentsJson = "{}",
                ),
            ).content,
        )
        assertTrue(getRes.getBoolean("ok"))
        assertTrue(getRes.getString("content").contains("约定周末去天文台看流星"))

        // Mode: replace_all with explicit revision
        val replaceAllRes = JSONObject(
            tools.execute(
                AgentToolProtocol.ToolCall(
                    id = "c4",
                    name = CharacterMemoryTools.WRITE,
                    argumentsJson = JSONObject()
                        .put("mode", "replace_all")
                        .put("revision", rev)
                        .put("content", "# 核心记忆\n全新剧情起点。")
                        .toString(),
                ),
            ).content,
        )
        assertTrue(replaceAllRes.getBoolean("ok"))
        assertTrue(CharacterMemoryRepository.snapshot(context, testKey).content.contains("全新剧情起点"))
    }

    @Test
    fun headerlessPlainTextCharacterMemoryIsAlwaysInjected() {
        val snapshot = CharacterMemoryRepository.replaceAll(context, testKey, "用户喜欢拿铁咖啡，角色答应一起去看海。")
        val memoryContext = RoleplayRunContext.buildMemoryContext(snapshot, 64_000)
        assertEquals(snapshot.revision, memoryContext.revision)
        assertTrue(memoryContext.coreContent.contains("用户喜欢拿铁咖啡"))

        val runContext = RoleplayRunContext(
            characterId = testKey,
            card = CharacterCardCodec.create("小满"),
            userName = "阿明",
            userDescription = "摄影师",
            contextWindow = 64_000,
            memory = memoryContext,
            memoryKey = testKey,
        )
        val personaContent = runContext.personaMessage().getString("content")
        assertTrue(personaContent.contains("<character_memory_core>"))
        assertTrue(personaContent.contains("用户喜欢拿铁咖啡"))
    }

    @Test
    fun projectMessagesInjectsAtDepthWorldbookEntriesAtRequestedDialogueDepth() {
        val card = CharacterCardCodec.decodeJson("""{
          "spec":"chara_card_v2",
          "data":{
            "name":"小满",
            "character_book":{
              "entries":[
                {"keys":["海边"],"content":"海风微凉，海鸥在盘旋。","enabled":true,"position":"at_depth","extensions":{"position":4,"depth":1,"role":0}}
              ]
            }
          }
        }""")
        val runContext = RoleplayRunContext(
            characterId = testKey,
            card = card,
            userName = "阿明",
            userDescription = "",
            contextWindow = 64_000,
        )
        val source = JSONArray()
            .put(runContext.personaMessage())
            .put(JSONObject().put("role", "user").put("content", "我们去海边吧"))
            .put(JSONObject().put("role", "assistant").put("content", "好呀，现在出发"))
        val projected = runContext.projectMessages(source)
        assertEquals(4, projected.length())
        // depth=1 inserts right before the last dialogue message (index 2 in 0-based source)
        assertTrue(projected.getJSONObject(2).getString("content").contains("海风微凉"))
        assertEquals("好呀，现在出发", projected.getJSONObject(3).getString("content"))
    }

    @Test
    fun preferencesStoreHandlesVoiceMemoryScopeAndMultiPersonas() {
        val charId = "char_pref_test"
        val storyId = "conv_123"
        assertEquals(
            CharacterMemoryRepository.storyKey(storyId),
            CharacterMemoryRepository.resolveMemoryKey(context, charId, storyId),
        )
        val updated = CharacterPreferencesStore.update(context, charId) {
            it.copy(
                voicePresetId = "Cherry",
                voiceRate = 1.25f,
                memoryIsolationMode = CharacterMemoryIsolationMode.CROSS_STORY_COMPANION,
            )
        }
        assertEquals("Cherry", updated.voicePresetId)
        assertEquals(1.25f, updated.voiceRate, 0.001f)
        assertEquals(charId, CharacterMemoryRepository.resolveMemoryKey(context, charId, storyId))

        val fallback = UserPersona("默认称呼", "默认描述")
        val list = CharacterPreferencesStore.upsertPersona(
            context,
            UserPersonaProfile(id = "p2", name = "旅人", description = "异世界旅人"),
            fallback,
        )
        assertEquals(2, list.size)
        CharacterPreferencesStore.update(context, charId) { it.copy(boundPersonaId = "p2") }
        val resolved = CharacterPreferencesStore.resolvePersonaForCharacter(context, charId, fallback)
        assertEquals("旅人", resolved.name)
        assertEquals("异世界旅人", resolved.description)
    }
}
