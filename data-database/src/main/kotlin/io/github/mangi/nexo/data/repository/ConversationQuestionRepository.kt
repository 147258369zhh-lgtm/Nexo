package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.storage.NexoCoreDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A text-only index; it never loads media or the full historical transcript. */
object ConversationQuestionRepository {
    suspend fun index(context: Context, conversationId: String) = withContext(Dispatchers.IO) {
        NexoCoreDatabase.get(context.applicationContext).conversationDao().questionIndex(conversationId)
    }
}
