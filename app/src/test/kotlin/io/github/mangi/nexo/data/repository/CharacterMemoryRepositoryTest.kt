package io.github.mangi.nexo.data.repository

import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.roleplay.CharacterMemoryTools
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CharacterMemoryRepositoryTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun storyMemoryIsScopedAndCannotTouchRealMemoryOrOtherCharacters() {
        val context = context()
        val real = AgentMemoryStore(context.filesDir)
        real.replaceAll("现实偏好")
        CharacterMemoryRepository.replaceAll(context, "character-a", "甲的剧情")
        CharacterMemoryRepository.replaceAll(context, "character-b", "乙的剧情")
        assertEquals("甲的剧情", CharacterMemoryRepository.snapshot(context, "character-a").content)
        assertEquals("乙的剧情", CharacterMemoryRepository.snapshot(context, "character-b").content)
        assertEquals("现实偏好", real.snapshot().content)
        assertThrows(IllegalArgumentException::class.java) {
            CharacterMemoryRepository.replaceAll(context, "../", "不能越界")
        }
    }

    @Test
    fun separateStoriesDoNotReadLegacyAndRestoreOnlyTheirOwnMemory() {
        val original = context()
        val restored = context()
        val first = CharacterMemoryRepository.storyKey("conversation-one")
        val second = CharacterMemoryRepository.storyKey("conversation-two")
        assertNotEquals(first, second)
        CharacterMemoryRepository.replaceAll(original, "same-character", "旧共享记录")
        assertEquals("", CharacterMemoryRepository.snapshot(original, first).content)
        CharacterMemoryRepository.replaceAll(original, first, "第一幕在港口")
        assertEquals("", CharacterMemoryRepository.snapshot(original, second).content)
        CharacterMemoryRepository.replaceAll(original, second, "第二个故事在山里")
        val backup = CharacterBackupData(assets = listOf(first, second).map {
            CharacterBackupAsset(it, memoryMd = CharacterMemoryRepository.snapshot(original, it).content)
        })
        assertThrows(IllegalArgumentException::class.java) { CharacterBackupTransfer.validate(backup, emptySet(), setOf(first)) }
        CharacterBackupTransfer.validate(backup, emptySet(), setOf(first, second))
        CharacterBackupTransfer.restoreMemories(restored, backup)
        assertEquals("第一幕在港口", CharacterMemoryRepository.snapshot(restored, first).content)
        assertEquals("第二个故事在山里", CharacterMemoryRepository.snapshot(restored, second).content)
        CharacterMemoryRepository.discard(restored, first)
        assertEquals("", CharacterMemoryRepository.snapshot(restored, first).content)
        assertEquals("第二个故事在山里", CharacterMemoryRepository.snapshot(restored, second).content)
    }

    @Test
    fun editorRevisionConflictPreservesConcurrentStoryWrite() {
        val context = context()
        val empty = CharacterMemoryRepository.snapshot(context, "character-a")
        val saved = CharacterMemoryRepository.replaceAllIfRevision(context, "character-a", empty.revision, "初始剧情")
        assertTrue(saved is AgentMemoryWriteResult.Success)
        CharacterMemoryRepository.replaceAll(context, "character-a", "运行中更新")
        val conflict = CharacterMemoryRepository.replaceAllIfRevision(context, "character-a", empty.revision, "过时草稿")
        assertTrue(conflict is AgentMemoryWriteResult.Conflict)
        assertEquals("运行中更新", CharacterMemoryRepository.snapshot(context, "character-a").content)
    }

    @Test
    fun disabledMemoryRejectsCharacterWritesBeforeOpeningTheStore(): Unit = runBlocking {
        val context = context()
        var enabled = true
        val tools = CharacterMemoryTools(context, "character-a") { enabled }
        enabled = false
        val result = tools.execute(AgentToolProtocol.ToolCall("call", CharacterMemoryTools.WRITE, "{}"))
        assertEquals("MEMORY_DISABLED", JSONObject(result.content).getString("code"))
        assertTrue(result.sensitive)
        assertFalse(File(context.filesDir, "roleplay").exists())
    }

    @Test
    fun layeredAppendWritesTheRequestedStoryLayer(): Unit = runBlocking {
        val context = context()
        CharacterMemoryRepository.replaceAll(context, "character-a", "剧情资料说明\n\n# 核心记忆\n主角住在城里")
        val revision = CharacterMemoryRepository.snapshot(context, "character-a").revision
        val result = CharacterMemoryTools(context, "character-a") { true }.execute(
            AgentToolProtocol.ToolCall(
                "call", CharacterMemoryTools.WRITE,
                JSONObject().put("revision", revision).put("mode", "append")
                    .put("layer", "project").put("content", "本章目标是寻找古书").toString(),
            ),
        )
        assertTrue(JSONObject(result.content).getBoolean("ok"))
        assertEquals(
            "剧情资料说明\n\n# 核心记忆\n主角住在城里\n\n# 项目记忆\n本章目标是寻找古书",
            CharacterMemoryRepository.snapshot(context, "character-a").content,
        )
    }

    private fun context(): Context {
        val files = temporaryFolder.newFolder()
        return object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = files
        }
    }

    @Test fun suppliedBindingCannotWhitelistAnInvalidId() {
        val unsafe = "../outside"
        val backup = CharacterBackupData(assets = listOf(CharacterBackupAsset(unsafe, memoryMd = "unsafe")))
        assertThrows(IllegalArgumentException::class.java) {
            CharacterBackupTransfer.validate(backup, setOf(unsafe))
        }
    }

    @Test fun linkedCharacterRootCannotRedirectReadsOrDiscard() {
        val context = context()
        val outside = temporaryFolder.newFolder()
        AgentMemoryStore(outside).replaceAll("private")
        val directory = File(context.filesDir, "roleplay").apply { mkdirs() }
        val link = File(directory, "linked").toPath()
        try {
            java.nio.file.Files.createSymbolicLink(link, outside.toPath())
        } catch (unavailable: Exception) {
            org.junit.Assume.assumeNoException(unavailable)
        }
        try {
            assertThrows(IllegalArgumentException::class.java) {
                CharacterMemoryRepository.snapshot(context, "linked")
            }
            assertThrows(IllegalArgumentException::class.java) {
                CharacterMemoryRepository.discard(context, "linked")
            }
            assertTrue(CharacterMemoryRepository.listCharacterIds(context).isEmpty())
            assertEquals("private", AgentMemoryStore(outside).snapshot().content)
        } finally {
            java.nio.file.Files.deleteIfExists(link)
        }
    }

    @Test fun failedBackupCleanupOnlyRemovesItsOwnStagedAvatars() {
        val context = context()
        CharacterRepository.initialize(context)
        val outside = temporaryFolder.newFile("avatar-keep.png").also { it.writeText("keep") }
        val failure = IllegalStateException("restore failed")
        CharacterBackupTransfer.discardAssets(mapOf("valid" to outside.absolutePath), failure)
        assertEquals("keep", outside.readText())
        assertTrue(failure.suppressed.single() is IllegalArgumentException)
    }
}
