package io.github.mangi.nexo.application.conversation

import io.github.mangi.nexo.data.repository.ConversationBranchGraph
import android.content.Context
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.db.NexoDatabase
import kotlinx.coroutines.flow.combine

internal object ConversationBranchQueries {
    fun observe(context: Context) = NexoDatabase.get(context).conversationDao().let { dao ->
        combine(dao.branchesFlow(), dao.conversationIdentitiesFlow(), dao.branchSetupsFlow(), ::Triple)
    }

    suspend fun sourceExcerpt(context: Context, conversationId: String?, messageId: String?): List<ConversationMessageEntity> {
        if (conversationId == null || messageId == null) return emptyList()
        val db = NexoDatabase.get(context)
        return ConversationBranchGraph.sourceExcerpt(db, db.conversationDao(), conversationId, messageId)
    }
}
