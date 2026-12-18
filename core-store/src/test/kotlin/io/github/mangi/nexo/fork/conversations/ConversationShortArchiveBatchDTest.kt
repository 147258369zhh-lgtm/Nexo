package io.github.mangi.nexo.fork.conversations

import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationShortArchiveBatchDTest {
    private val dayMs = 24L * 60L * 60L * 1000L

    @Test
    fun shortConversationsArchiveEarlyWhileRespectingExemptionsAndLongChats() {
        val now = 100 * dayMs
        val fourDaysAgo = now - 4 * dayMs
        val extensions = listOf(
            ext("short-chat", fourDaysAgo),
            ext("long-chat", fourDaysAgo),
            ext("pinned-short", fourDaysAgo),
            ext("fresh-short", now - dayMs),
        )
        val eligibilityMap = mapOf(
            "short-chat" to ConversationArchiveEligibility(isPinned = false, isMeeting = false, isRunning = false, isExempt = false, messageCount = 2),
            "long-chat" to ConversationArchiveEligibility(isPinned = false, isMeeting = false, isRunning = false, isExempt = false, messageCount = 10),
            "pinned-short" to ConversationArchiveEligibility(isPinned = true, isMeeting = false, isRunning = false, isExempt = false, messageCount = 2),
            "fresh-short" to ConversationArchiveEligibility(isPinned = false, isMeeting = false, isRunning = false, isExempt = false, messageCount = 2),
        )

        val archived = ConversationArchivePolicy.eligibleConversationIds(
            extensions = extensions,
            settings = ConversationArchiveSettings(enabled = true, idleDays = 30, exemptPinned = true),
            nowMillis = now,
            eligibility = { eligibilityMap.getValue(it) },
            shortSettings = ShortConversationArchiveSettings(enabled = true, maxMessages = 4, idleDays = 3),
        )

        assertEquals(listOf("short-chat"), archived)
    }

    private fun ext(id: String, lastActiveAt: Long) = ConversationExtension(
        conversationId = id,
        lastActiveAt = lastActiveAt,
        createdAt = lastActiveAt,
        updatedAt = lastActiveAt,
    )
}
