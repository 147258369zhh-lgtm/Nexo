package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.roleplay.CharacterCardPng
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.model.RoleplayBinding

internal object CharacterRepository : CharacterLibrary<NexoDatabase>(
    databaseFor = { NexoDatabase.get(it) },
    characterDao = NexoDatabase::characterDao,
    discardMemory = CharacterMemoryRepository::discard,
) {
    const val MAX_FILE_BYTES = CharacterCardPng.MAX_FILE_BYTES

    data class Story(val id: String, val title: String)

    suspend fun recentStories(characterId: String): List<Story> {
        val dao = NexoDatabase.get(appContext()).conversationDao()
        val decoded = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val result = mutableListOf<Story>()
        var offset = 0
        while (result.size < 20) {
            val page = dao.storyRowsDecoded(50, offset)
            page.forEach { row ->
                val binding = runCatching { decoded.decodeFromString<RoleplayBinding>(row.roleplayJson) }.getOrNull()
                if (binding?.characterId == characterId && result.size < 20) result += Story(row.id, row.title)
            }
            if (page.size < 50) break
            offset += page.size
        }
        return result
    }
}
