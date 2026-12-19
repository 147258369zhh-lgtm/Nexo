package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.roleplay.CharacterCardPng
import io.github.mangi.nexo.storage.NexoCoreDatabase

object CharacterRepository : CharacterLibrary<NexoCoreDatabase>(
    databaseFor = { NexoCoreDatabase.get(it) },
    characterDao = NexoCoreDatabase::characterDao,
    discardMemory = CharacterMemoryRepository::discard,
) {
    const val MAX_FILE_BYTES = CharacterCardPng.MAX_FILE_BYTES

    data class Story(val id: String, val title: String)

    suspend fun recentStories(characterId: String): List<Story> =
        recentStoryRows(NexoCoreDatabase.get(appContext()).conversationDao(), characterId, ::Story)
}
