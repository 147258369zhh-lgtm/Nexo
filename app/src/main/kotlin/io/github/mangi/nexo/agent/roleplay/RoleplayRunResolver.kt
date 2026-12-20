package io.github.mangi.nexo.agent.roleplay

import android.content.Context
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.repository.CharacterRepository

internal object RoleplayRunResolver {
    suspend fun resolve(
        context: Context,
        conversationId: String,
        contextWindow: Int?,
        memoryEnabled: Boolean,
    ): RoleplayRunContext? = RoleplayRunContext.resolve(
        context, conversationId, contextWindow, memoryEnabled,
        readBinding = { NexoDatabase.get(context).conversationDao().roleplayJson(it) },
        readCard = {
            CharacterRepository.initialize(context)
            CharacterRepository.get(it)?.card
        },
    )
}
