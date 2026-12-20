package io.github.zhh_lgtm.nexo.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatAutoReadPolicyTest {
    private data class Reply(val id: String, val text: String, val streaming: Boolean = false)
    private val policy = ChatAutoReadPolicy<Any, Reply>(
        userMessage = { it == "user" },
        interrupted = { it == "stop" },
        answer = { it as? Reply },
        id = Reply::id,
        streaming = Reply::streaming,
        content = Reply::text,
    )

    @Test fun blankOrStreamingTailNeverFallsBackToAnEarlierReply() {
        val reply = Reply("start", "answer")
        assertNull(policy.completed(listOf(reply, Reply("end", "  ")), "start"))
        assertNull(policy.completed(listOf(reply, Reply("end", "part", true)), "start"))
        assertNull(policy.completed(listOf(reply, "stop"), "start"))
        assertEquals(reply, policy.completed(listOf("stop", "user", reply, "trace"), "start"))
    }

    @Test fun onlyTheActiveUserTurnCanBeWatched() {
        val reply = Reply("start", "answer", true)
        assertNull(policy.streamingId(listOf(reply, "user")))
        assertEquals("start", policy.streamingId(listOf("user", reply, "trace")))
    }
}
