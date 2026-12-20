package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.agent.roleplay.CharacterCardCodec
import io.github.mangi.nexo.agent.roleplay.CharacterCardPng
import io.github.mangi.nexo.data.model.RoleplayBinding
import io.github.mangi.nexo.data.model.RoleplayMessageState
import io.github.mangi.nexo.data.db.CharacterEntity
import io.github.mangi.nexo.data.db.ConversationEntity
import androidx.room.RoomDatabase
import io.github.mangi.nexo.data.db.CharacterDao
import io.github.mangi.nexo.data.db.UserPersonaEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Base64

@Serializable
data class CharacterBackupData(
    val characters: List<CharacterEntity> = emptyList(),
    val persona: UserPersonaEntity? = null,
    val assets: List<CharacterBackupAsset> = emptyList(),
)

@Serializable
data class CharacterBackupAsset(
    val characterId: String,
    val avatarBase64: String? = null,
    val memoryMd: String = "",
)

/** 备份内只传文件内容，恢复时重新生成当前设备的私有路径。 */
abstract class CharacterBackupStore<DB : RoomDatabase>(
    private val databaseFor: (Context) -> DB,
    private val characterDao: (DB) -> CharacterDao,
    private val library: CharacterLibrary<DB>,
    private val memories: CharacterMemoryStore,
    private val merge: (String, String) -> String,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    suspend fun snapshot(context: Context, boundAvatars: Map<String, String?>, storyKeys: Set<String> = emptySet()): CharacterBackupData {
        library.initialize(context)
        val dao = characterDao(databaseFor(context))
        val characters = dao.characters()
        val indexed = characters.associateBy { it.id }
        val ids = indexed.keys + boundAvatars.keys
        return CharacterBackupData(
            characters = characters,
            persona = dao.persona(),
            assets = ids.map { id ->
                val avatar = indexed[id]?.avatarPath
                    ?: boundAvatars[id]
                CharacterBackupAsset(
                    characterId = id,
                    avatarBase64 = library.avatarBytes(avatar)?.let { Base64.getEncoder().encodeToString(it) },
                    memoryMd = memories.snapshot(context, id).content,
                )
            } + storyKeys.mapNotNull { key ->
                val memory = memories.snapshot(context, key).content
                memory.takeIf(String::isNotBlank)?.let { CharacterBackupAsset(key, memoryMd = it) }
            },
        )
    }

    fun avatarReference(row: ConversationEntity): Pair<String, String?>? =
        binding(row)?.let { it.characterId to it.avatarPath }

    fun validate(data: CharacterBackupData, bindingIds: Set<String>, storyKeys: Set<String> = emptySet()) {
        val ids = data.characters.map { it.id }
        require(ids.size == ids.toSet().size && ids.all(::validId)) { "备份中的角色 ID 重复或无效" }
        data.characters.forEach { character ->
            val card = CharacterCardCodec.decodeJson(character.cardJson)
            require(card.name.length <= 512) { "备份中的角色名称过长" }
        }
        val assets = data.assets.map { it.characterId }
        require(assets.size == assets.toSet().size && assets.all { validId(it) && (it in ids || it in bindingIds || it in storyKeys) }) { "备份中的角色资源无效" }
        data.assets.forEach { asset ->
            require(asset.memoryMd.toByteArray(Charsets.UTF_8).size <= 1024 * 1024) { "角色记忆超过 1 MiB 限制" }
            require(asset.characterId !in storyKeys || asset.avatarBase64 == null) { "独立剧情记忆不接受图片资源" }
            asset.avatarBase64?.let {
                require(it.length <= ((CharacterCardPng.MAX_FILE_BYTES + 2) / 3) * 4) { "备份中的角色图片无效" }
                val bytes = Base64.getDecoder().decode(it)
                require(bytes.size <= CharacterCardPng.MAX_FILE_BYTES && CharacterCardPng.isPng(bytes)) { "备份中的角色图片无效" }
                CharacterCardPng.validate(bytes)
            }
        }
        data.persona?.let {
            require(it.id == "main" && it.name.isNotBlank() && it.name.length <= 256) { "备份中的用户人设无效" }
            require(it.description.toByteArray(Charsets.UTF_8).size <= 1024 * 1024) { "用户设定超过 1 MiB 限制" }
        }
    }

    fun validateBindings(conversations: List<ConversationEntity>): List<RoleplayBinding> =
        conversations.mapNotNull { binding(it) }.onEach { binding ->
            require(validId(binding.characterId)) { "备份中的角色会话 ID 无效" }
            CharacterCardCodec.decodeJson(binding.cardSnapshotJson)
            require(binding.userName.length <= 256 && binding.userDescription.toByteArray(Charsets.UTF_8).size <= 1024 * 1024) {
                "备份中的角色用户设定过大"
            }
        }

    fun validateRevisions(row: ConversationEntity, messageTypes: Map<String, String>) {
        if (row.revisionsJson.isBlank()) return
        val state = json.decodeFromString<RoleplayMessageState>(row.revisionsJson)
        state.links.forEach { (id, link) ->
            require(messageTypes[id] in setOf("user", "assistant") && link.transcriptMessageId.isNotBlank() && link.blockOrder >= 0) {
                "备份中的正文关联缺少有效消息"
            }
        }
        state.revisions.forEach { (id, revision) ->
            require(id in state.links && revision.candidates.isNotEmpty() && revision.selected in revision.candidates.indices) {
                "备份中的正文候选或选中版本无效"
            }
        }
        state.pendingRewrites.forEach { (runId, target) ->
            require(runId.isNotBlank() && target in state.links && messageTypes[target] == "assistant") {
                "备份中的重新生成目标无效"
            }
        }
    }

    fun restoreAssets(context: Context, data: CharacterBackupData): Map<String, String> {
        library.initialize(context)
        val paths = mutableMapOf<String, String>()
        try {
            data.assets.forEach { asset ->
                asset.avatarBase64?.let { encoded ->
                    paths[asset.characterId] = library.writeAvatar(
                        asset.characterId, Base64.getDecoder().decode(encoded), uniqueName = true,
                    )
                }
            }
            return paths
        } catch (failure: Throwable) {
            discardAssets(paths, failure)
            throw failure
        }
    }

    fun discardAssets(paths: Map<String, String>, failure: Throwable) {
        paths.forEach { (id, path) ->
            try {
                library.discardStagedAvatar(id, path)
            } catch (cleanup: Exception) {
                failure.addSuppressed(cleanup)
            }
        }
    }

    fun restoreMemories(context: Context, data: CharacterBackupData) {
        data.assets.forEach { memories.replaceAll(context, it.characterId, it.memoryMd) }
    }

    fun mergeMemories(context: Context, data: CharacterBackupData) {
        data.assets.forEach { asset ->
            val incoming = asset.memoryMd.trim()
            if (incoming.isBlank()) return@forEach
            memories.mergeBackup(context, asset.characterId, incoming, merge)
        }
    }

    fun remapConversation(row: ConversationEntity, avatarPaths: Map<String, String>): ConversationEntity {
        val binding = binding(row) ?: return row
        return row.copy(roleplayJson = json.encodeToString(binding.copy(avatarPath = avatarPaths[binding.characterId])))
    }

    private fun binding(row: ConversationEntity): RoleplayBinding? = row.roleplayJson.takeIf(String::isNotBlank)?.let {
        json.decodeFromString<RoleplayBinding>(it)
    }

    private fun validId(id: String): Boolean = id.matches(Regex("[A-Za-z0-9_-]{1,128}"))
}
