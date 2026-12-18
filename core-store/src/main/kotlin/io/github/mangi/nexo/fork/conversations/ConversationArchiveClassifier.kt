package io.github.mangi.nexo.fork.conversations

import android.content.Context
import io.github.mangi.nexo.agent.model.ConversationArchiveDecision

fun interface ConversationArchiveClassifier {
    suspend fun classify(
        context: Context,
        conversationId: String,
        title: String,
        lastActiveAt: Long,
        messageCount: Int,
        ageDays: Int,
        excerpts: List<String>,
    ): ConversationArchiveDecision
}
