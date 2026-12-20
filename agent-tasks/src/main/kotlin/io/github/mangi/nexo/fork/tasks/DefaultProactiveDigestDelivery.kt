package io.github.mangi.nexo.fork.tasks

import android.content.Context
import io.github.mangi.nexo.data.db.ConversationDao
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class DefaultProactiveDigestDelivery(
    context: Context,
    private val automatic: Boolean,
    private val notifications: ProactiveNotifications,
    private val inTransaction: suspend (Context, suspend (ConversationDao) -> Unit) -> Unit,
) : ProactiveDigestDelivery {
    private val appContext = context.applicationContext ?: context

    override suspend fun deliverToDedicatedChat(
        period: ProactiveDigestPeriod,
        title: String,
        markdownBody: String,
        nowMs: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        tryProactiveSource {
            inTransaction(appContext) write@{ dao ->
                val prefix = "digest-${period.name.lowercase()}-$nowMs"
                val messageId = if (automatic) prefix else "$prefix-${UUID.randomUUID().toString().take(8)}"
                if (automatic && dao.hasMessage(DIGEST_CONVERSATION_ID, messageId)) return@write
                val existing = dao.conversationMetadataRow(DIGEST_CONVERSATION_ID)
                if (existing == null) {
                    dao.insertConversations(
                        listOf(
                            ConversationEntity(
                                id = DIGEST_CONVERSATION_ID,
                                title = DIGEST_CONVERSATION_TITLE,
                                thinkingEnabled = false,
                                createdAt = nowMs,
                                updatedAt = nowMs,
                                isPinned = false,
                            ),
                        ),
                    )
                } else {
                    dao.updateConversationTitle(
                        conversationId = DIGEST_CONVERSATION_ID,
                        title = existing.title.ifBlank { DIGEST_CONVERSATION_TITLE },
                        updatedAt = maxOf(existing.updatedAt, nowMs),
                        isPinned = existing.isPinned,
                    )
                }
                val nextIndex = dao.nextMessageIndex(DIGEST_CONVERSATION_ID)
                val message = ConversationMessageEntity(
                    id = messageId,
                    conversationId = DIGEST_CONVERSATION_ID,
                    sortIndex = nextIndex,
                    type = "assistant",
                    content = markdownBody,
                    renderMarkdown = true,
                )
                dao.insertMessages(listOf(message))
            }
            true
        }.getOrDefault(false)
    }

    override fun postDigestNotification(
        period: ProactiveDigestPeriod,
        title: String,
        summary: String,
        fullBody: String,
        openDigestChat: Boolean,
    ): Boolean = notifications.postDigest(appContext, period, title, summary, fullBody, openDigestChat)

    companion object {
        const val DIGEST_CONVERSATION_ID = "nexo_proactive_digest_feed"
        const val DIGEST_CONVERSATION_TITLE = "晨晚报简报"
    }
}
