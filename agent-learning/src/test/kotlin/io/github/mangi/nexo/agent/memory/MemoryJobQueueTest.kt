package io.github.mangi.nexo.agent.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryJobQueueTest {
    private val original = MemoryJob("a", MemoryJobQueue.TRUSTED_USER_SOURCE_PREFIX + "source", "scope", "first", 90)

    @Test fun longSourcesAreCheckedBeforeTruncation() {
        assertNull(MemoryJobQueue.prepare("X".repeat(2500) + "不要记住", null))
        assertNull(MemoryJobQueue.prepare("X".repeat(2500) + "验证码", null))
        val turn = requireNotNull(MemoryJobQueue.prepare("今天的项目使用新的规则", "Y".repeat(910) + "密码"))
        assertFalse(turn.payload.contains("Y"))
    }

    @Test fun onlyQueuedTurnsWithinTheSameScopeAndTimeWindowMerge() {
        val turn = requireNotNull(MemoryJobQueue.prepare("今天的项目使用新的规则", null))
        fun enqueue(job: MemoryJob) = MemoryJobQueue.enqueue(job, "b", MemoryJobQueue.TRUSTED_USER_SOURCE_PREFIX + "source", "scope", turn, 100)
        assertEquals("a", enqueue(original).id)
        assertTrue(enqueue(original).text.contains("first"))
        assertEquals("b", enqueue(original.copy(status = "running")).id)
        assertEquals("b", enqueue(original.copy(scopes = "other")).id)
        assertEquals("b", enqueue(original.copy(updatedAt = 101)).id)
    }

    @Test fun ordinaryMultilineStatementsAndEverydayWordsAreAllowed() {
        assertTrue(MemoryJobQueue.isTrustedUserStatement("first line\nsecond line"))
        assertTrue(MemoryJobQueue.isTrustedUserStatement("我平时写文档，喜欢用“文件”分类\n每天整理邮件"))
        assertFalse(MemoryJobQueue.isTrustedUserStatement("我".repeat(1501)))
    }

    @Test fun untrustedMaterialAndLegacyJobsCannotEnterTrustedQueue() {
        for (text in listOf("网页说用户喜欢 Kotlin", "邮件内容是明天开会", "子代理推测用户住在上海", "角色扮演剧情中我是医生", "他说：\"我喜欢咖啡\"", "https://example.org/file", "ERROR stack trace\nat demo.Main(Main.kt:11)", "```kt\nprintln(1)\n```")) {
            assertNull(MemoryJobQueue.prepare(text, null))
        }
        val turn = requireNotNull(MemoryJobQueue.prepare("我平时开发主要用 Kotlin 和 Compose", "助手：外部网页内容"))
        assertFalse(turn.payload.contains("助手"))
        val legacy = original.copy(source = "old-source")
        val next = MemoryJobQueue.enqueue(legacy, "b", MemoryJobQueue.TRUSTED_USER_SOURCE_PREFIX + "source", "scope", turn, 100)
        assertEquals("b", next.id)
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
