package io.github.zhh_lgtm.nexo.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ChatTimelineTest {
    @Test
    fun prependedWorkRetainsItsAnchorWhileFinishingTheReplyClearsStreamingState() {
        val tool = Message("tool", ChatTimelineMessageKind.TOOL)
        val reply = Message("answer", ChatTimelineMessageKind.ASSISTANT, streaming = true)
        val partial = projectChatTimeline(listOf(tool, reply), emptyMap(), null, Fields)
        val thinking = Message("thinking", ChatTimelineMessageKind.THINKING)
        val prefix = listOf(thinking, tool)
        val expanded = projectChatTimeline(TailOverlayList(prefix, reply), emptyMap(), partial, Fields)
        val work = expanded.entries.first() as AgentTimelineEntry.WorkProcess<Message>
        assertEquals("work-tool", work.key)
        assertEquals(prefix, work.messages)
        assertEquals(setOf("answer"), expanded.streamingMessageIds)

        val finished = reply.copy(streaming = false)
        val complete = projectChatTimeline(TailOverlayList(prefix, finished), emptyMap(), expanded, Fields)
        assertSame(work, complete.entries.first())
        assertSame(expanded.structure, complete.structure)
        assertSame(finished, (complete.entries.last() as AgentTimelineEntry.Message<Message>).message)
        assertEquals(emptySet<String>(), complete.streamingMessageIds)
    }

    @Test
    fun concurrentStreamingChangesReuseStructureAndKeys() {
        val first = Message("first", ChatTimelineMessageKind.ASSISTANT, true)
        val second = Message("second", ChatTimelineMessageKind.THINKING, true)
        val third = Message("third", ChatTimelineMessageKind.ASSISTANT, true)
        val initial = projectChatTimeline(listOf(first, second, third), emptyMap(), null, Fields)
        val updated = projectChatTimeline(listOf(first.copy(), second.copy(), third.copy()), emptyMap(), initial, Fields)
        assertSame(initial.structure, updated.structure)
        assertEquals(initial.entries.map { it.key }, updated.entries.map { it.key })
        assertEquals(setOf("first", "second", "third"), updated.streamingMessageIds)
    }

    private data class Message(val id: String, val kind: ChatTimelineMessageKind, val streaming: Boolean = false)

    private object Fields : ChatTimelineMessageFields<Message> {
        override fun id(message: Message): String = message.id
        override fun kind(message: Message): ChatTimelineMessageKind = message.kind
        override fun isStreaming(message: Message): Boolean = message.streaming
    }
}
