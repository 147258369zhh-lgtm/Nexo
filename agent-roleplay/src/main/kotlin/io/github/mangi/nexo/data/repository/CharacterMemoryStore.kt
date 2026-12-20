package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.data.model.CharacterMemoryIsolationMode
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlin.io.path.deleteRecursively

/** 角色剧情记忆存储：默认按会话隔离，支持在角色设置中切换为跨剧情延续。 */
abstract class CharacterMemoryStore {
    fun storyKey(conversationId: String): String = "story_" + java.security.MessageDigest.getInstance("SHA-256")
        .digest(conversationId.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

    fun resolveMemoryKey(context: Context, characterId: String, conversationId: String): String =
        when (CharacterPreferencesStore.memoryMode(context, characterId)) {
            CharacterMemoryIsolationMode.CROSS_STORY_COMPANION -> characterId
            CharacterMemoryIsolationMode.PER_STORY -> storyKey(conversationId)
        }

    fun listCharacterIds(context: Context): List<String> =
        roleplayDirectory(context).listFiles().orEmpty().filter { directory ->
            !directory.name.startsWith("story_") && directory.name.matches(characterIdPattern) &&
                Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS) &&
                Files.isDirectory(File(directory, "memory").toPath(), NOFOLLOW_LINKS) &&
                Files.isRegularFile(File(directory, "memory/MEMORY.md").toPath(), NOFOLLOW_LINKS)
        }.map { it.name }

    fun snapshot(context: Context, characterId: String): AgentMemorySnapshot =
        store(context, characterId).snapshot()

    fun read(
        context: Context,
        characterId: String,
        query: String? = null,
        startLine: Int = 1,
        maxChars: Int = 12_000,
    ): AgentMemoryReadResult = store(context, characterId).read(query, startLine, maxChars)

    fun mutate(
        context: Context,
        characterId: String,
        mutation: AgentMemoryMutation,
    ): AgentMemoryWriteResult = store(context, characterId).mutate(mutation)

    fun replaceAll(context: Context, characterId: String, content: String): AgentMemorySnapshot =
        store(context, characterId).replaceAll(content)

    fun replaceAllIfRevision(
        context: Context,
        characterId: String,
        revision: String,
        content: String,
    ): AgentMemoryWriteResult = store(context, characterId).replaceAllIfRevision(content, revision)

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    fun discard(context: Context, characterId: String) {
        val root = characterDirectory(context, characterId)
        AgentMemoryStore(root).withExclusiveAccess {
            characterDirectory(context, characterId).toPath().deleteRecursively()
        }
    }

    internal fun mergeBackup(context: Context, characterId: String, content: String, merge: (String, String) -> String) =
        store(context, characterId).mergeBackup(content, merge)

    private fun store(context: Context, characterId: String): AgentMemoryStore =
        AgentMemoryStore(characterDirectory(context, characterId))
}

private val characterIdPattern = Regex("[A-Za-z0-9_-]{1,128}")

internal fun roleplayDirectory(context: Context): File =
    File(context.applicationContext.filesDir, "roleplay").also {
        require(!Files.isSymbolicLink(it.toPath())) { "角色目录路径无效" }
    }

internal fun characterDirectory(context: Context, id: String): File {
    require(id.matches(characterIdPattern)) { "角色记忆标识无效" }
    return File(roleplayDirectory(context), id).also {
        require(!Files.isSymbolicLink(it.toPath())) { "角色目录路径无效" }
    }
}
