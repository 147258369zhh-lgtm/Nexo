package io.github.mangi.nexo.agent.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryJobQueueTest {
    private val original = MemoryJob("a", "source", "scope", "first", 90)

    @Test fun longSourcesAreCheckedBeforeTruncation() {
        assertNull(MemoryJobQueue.prepare("X".repeat(2500) + "不要记住", null))
        assertNull(MemoryJobQueue.prepare("X".repeat(2500) + "验证码", null))
        val turn = requireNotNull(MemoryJobQueue.prepare("今天的项目使用新的规则", "Y".repeat(910) + "密码"))
        assertFalse(turn.payload.contains("Y"))
    }

    @Test fun onlyQueuedTurnsWithinTheSameScopeAndTimeWindowMerge() {
        val turn = requireNotNull(MemoryJobQueue.prepare("今天的项目使用新的规则", null))
        fun enqueue(job: MemoryJob) = MemoryJobQueue.enqueue(job, "b", "source", "scope", turn, 100)
        assertEquals("a", enqueue(original).id)
        assertTrue(enqueue(original).text.contains("first"))
        assertEquals("b", enqueue(original.copy(status = "running")).id)
        assertEquals("b", enqueue(original.copy(scopes = "other")).id)
        assertEquals("b", enqueue(original.copy(updatedAt = 101)).id)
    }

    @Test fun retryPreservesTextUntilTerminalAndFinishingClearsIt() {
        val started = MemoryJobQueue.start(original, 100)
        assertEquals("first", MemoryJobQueue.retry(started, "timeout", 150).text)
        val last = MemoryJobQueue.retry(started.copy(attempts = 3), "timeout", 160)
        assertEquals("failed", last.status)
        assertEquals("", last.text)
        assertEquals("", MemoryJobQueue.finish(started, 1, 170).text)
    }
}
