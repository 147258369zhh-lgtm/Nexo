package io.github.zhh_lgtm.nexo.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ChatMessageQueueTest {
    private data class Message(val id: String, val interrupt: Boolean = false)
    private data class Attachment(val id: String, val uri: String)

    private val reducer = ChatMessageQueue(Message::id, Message::interrupt) { item, flag ->
        item.copy(interrupt = flag)
    }

    @Test
    fun compactionBlocksPromotionEvenWhileStreaming() {
        val retained = listOf(Message("interrupt", true), Message("queued"))

        val (after, candidate) = reducer.promoteToInterrupt(retained, "queued", isStreaming = true, isCompacting = true)

        assertSame(retained, after)
        assertNull(candidate)
    }

    @Test
    fun userStopCancelsAutomaticSendAndKeepsUnsentInterruptAvailable() {
        val first = Message("interrupt", true)
        val queued = listOf(first, Message("queued"))

        val (normalQueue, normalCandidate) = reducer.nextToSendAfterRun(queued, stoppedByUser = false)
        val (retained, stoppedCandidate) = reducer.nextToSendAfterRun(queued, stoppedByUser = true)
        val (retryQueue, retryCandidate) = reducer.promoteToInterrupt(retained, first.id,
            isStreaming = false, isCompacting = false)

        assertSame(queued, normalQueue)
        assertSame(first, normalCandidate)
        assertNull(stoppedCandidate)
        assertEquals(listOf(Message("interrupt"), Message("queued")), retained)
        assertSame(retained, retryQueue)
        assertSame(retained.first(), retryCandidate)
    }

    @Test
    fun recallKeepsCurrentAttachmentsWhenAQueuedAttachmentHasTheSameId() {
        val current = Attachment("same-file", "current-content")
        val new = Attachment("other-file", "queued-content")
        val draft = ChatQueueDraft<Attachment, Attachment>(
            text = "queued text", images = emptyList(),
            files = listOf(Attachment(current.id, "old-content"), new), selectedSkillIds = listOf("queued-skill"),
        )

        val restored = draft.restoreOver("unsent text  ", emptyList(), listOf(current), Attachment::id, Attachment::id)

        assertEquals("unsent text\nqueued text", restored.text)
        assertEquals(listOf(current, new), restored.files)
        assertEquals(listOf("queued-skill"), restored.selectedSkillIds)
    }
}
