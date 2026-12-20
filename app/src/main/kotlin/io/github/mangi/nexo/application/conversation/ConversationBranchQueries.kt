package io.github.mangi.nexo.application.conversation

import io.github.mangi.nexo.data.repository.ConversationBranchGraph
import android.content.Context
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.db.NexoDatabase

internal object ConversationBranchQueries {
    fun observe(context: Context) = NexoDatabase.get(context).conversationDao().observeBranchGraph()

    suspend fun sourceExcerpt(context: Context, conversationId: String?, messageId: String?): List<ConversationMessageEntity> {
        if (conversationId == null || messageId == null) return emptyList()
        val db = NexoDatabase.get(context)
        return ConversationBranchGraph.sourceExcerpt(db, db.conversationDao(), conversationId, messageId)
    }
}
