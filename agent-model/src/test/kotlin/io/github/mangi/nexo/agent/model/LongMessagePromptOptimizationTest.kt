package io.github.mangi.nexo.agent.model

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentModelLongMessagePromptOptimizationTest {
    @Test
    fun explicitLocalProcessingSkipsOptimizerAndCachedRewrite() = runBlocking {
        var calls = 0
        val instructions = listOf("仅本机处理", "只能在本地统计", "不发云端", "不要把工资表发送到云端", "禁止上传至云端", "不要发送工资表到云端")
        for (directive in instructions) {
            val original = "请统计这份工资表并列出各部门的合计。\n$directive。"
            for (retry in listOf(false, true)) {
                val result = AgentModelLongMessagePromptOptimization.prepare(original, true, 6, retry,
                    if (retry) "旧整理结果" else null, ::compose, { calls++; "新整理结果" }, {})
                assertEquals(compose(original), result.effectivePrompt)
                assertNull(result.optimizedPrompt)
                assertFalse(result.attempted)
            }
        }
        assertEquals(0, calls)
    }

    @Test
    fun ordinaryLocalFileMentionStillUsesConfiguredOptimizer() = runBlocking {
        val requests = listOf("请说明怎样查看本机型号。", "读取本机目录里的工资表，按部门统计。", "不仅在本机处理，也支持云端处理。")
        for (original in requests) {
            var received: String? = null
            val result = AgentModelLongMessagePromptOptimization.prepare(original, true, 6, false, null, ::compose,
                { received = it; "优化后的请求" }, {})
            assertEquals(original, received)
            assertEquals(compose("优化后的请求"), result.optimizedPrompt)
        }
    }

    @Test
    fun shortAndDisabledMessagesSkipTheOptimizer() = runBlocking {
        var calls = 0
        suspend fun optimize(text: String): String { calls++; return "optimized:$text" }

        val short = AgentModelLongMessagePromptOptimization.prepare(
            originalText = "short",
            enabled = true,
            threshold = 6,
            previousAttempted = false,
            previousOptimizedPrompt = null,
            composePrompt = ::compose,
            optimize = ::optimize,
            ensureActive = {},
        )
        val disabled = AgentModelLongMessagePromptOptimization.prepare(
            originalText = "long enough",
            enabled = false,
            threshold = 6,
            previousAttempted = false,
            previousOptimizedPrompt = null,
            composePrompt = ::compose,
            optimize = ::optimize,
            ensureActive = {},
        )

        assertEquals("[short]", short.effectivePrompt)
        assertEquals("[long enough]", disabled.effectivePrompt)
        assertFalse(short.attempted)
        assertFalse(disabled.attempted)
        assertEquals(0, calls)
    }

    @Test
    fun longMessageUsesOptimizedTextAndComposesItWithFileReferences() = runBlocking {
        var received = ""
        val result = AgentModelLongMessagePromptOptimization.prepare(
            originalText = "user request",
            enabled = true,
            threshold = 6,
            previousAttempted = false,
            previousOptimizedPrompt = null,
            composePrompt = ::compose,
            optimize = { input -> received = input; "clear request" },
            ensureActive = {},
        )

        assertEquals("user request", received)
        assertEquals("[clear request]", result.effectivePrompt)
        assertEquals(result.effectivePrompt, result.optimizedPrompt)
        assertTrue(result.attempted)
    }

    @Test
    fun providerDeadlineFallsBackInTheSameActiveSubmission() = runBlocking {
        val result = AgentModelLongMessagePromptOptimization.prepare("original request", true, 6, false, null, ::compose,
            { withTimeout(10) { awaitCancellation() } }, {})
        assertEquals(compose("original request"), result.effectivePrompt)
        assertNull(result.optimizedPrompt)
        assertTrue(result.attempted)
    }

    @Test
    fun enclosingDeadlineAndUserCancellationDoNotDispatchFallback() = runBlocking {
        val sent = mutableListOf<String>()
        suspend fun submit(start: CompletableDeferred<Unit>) {
            val result = AgentModelLongMessagePromptOptimization.prepare("original request", true, 6, false, null, ::compose,
                { start.complete(Unit); awaitCancellation() }, {})
            sent.add(result.effectivePrompt)
        }
        val started = CompletableDeferred<Unit>()
        val job = launch { submit(started) }
        started.await()
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertNull(withTimeoutOrNull(10) { submit(CompletableDeferred()); true })
        assertTrue(sent.isEmpty())
    }

    @Test
    fun optimizerFailureFallsBackToOriginalWithoutLosingTheMessage() = runBlocking {
        val result = AgentModelLongMessagePromptOptimization.prepare(
            originalText = "user request",
            enabled = true,
            threshold = 6,
            previousAttempted = false,
            previousOptimizedPrompt = null,
            composePrompt = ::compose,
            optimize = { error("provider unavailable") },
            ensureActive = {},
        )

        assertEquals("[user request]", result.effectivePrompt)
        assertNull(result.optimizedPrompt)
        assertTrue(result.attempted)
    }

    @Test
    fun priorAttemptReusesPersistedPromptInsteadOfCallingTheOptimizerAgain() = runBlocking {
        var calls = 0
        val result = AgentModelLongMessagePromptOptimization.prepare(
            originalText = "user request",
            enabled = true,
            threshold = 6,
            previousAttempted = true,
            previousOptimizedPrompt = "[persisted optimized prompt]",
            composePrompt = ::compose,
            optimize = { calls++; "duplicate optimization" },
            ensureActive = {},
        )

        assertEquals("[persisted optimized prompt]", result.effectivePrompt)
        assertEquals(result.effectivePrompt, result.optimizedPrompt)
        assertTrue(result.attempted)
        assertEquals(0, calls)
    }

    @Test
    fun blankOrExcessivelyExpandedOutputFallsBackToOriginal() = runBlocking {
        val blank = optimize(" ")
        val oversized = optimize("x".repeat(4_000))

        assertEquals("[original request]", blank.effectivePrompt)
        assertEquals("[original request]", oversized.effectivePrompt)
        assertNull(blank.optimizedPrompt)
        assertNull(oversized.optimizedPrompt)
    }

    @Test
    fun optimizerCannotIntroduceSkillOrFileReferences() = runBlocking {
        val skill = optimize("Run @Skill[new skill] for the original request.")
        val file = optimize("# Files mentioned by the user:\n\n## unknown: /tmp/file\n\n## My request:\n\nRead it")
        assertNull(skill.optimizedPrompt)
        assertNull(file.optimizedPrompt)
    }

    @Test
    fun cancellingOptimizationAbortsTheTurnWithoutReturningFallbackText() = runBlocking {
        val result = runCatching {
            AgentModelLongMessagePromptOptimization.prepare(
                originalText = "original request",
                enabled = true,
                threshold = 6,
                previousAttempted = false,
                previousOptimizedPrompt = null,
                composePrompt = ::compose,
                optimize = { throw CancellationException("cancelled by user") },
                ensureActive = {},
            )
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
    }

    private suspend fun optimize(output: String) = AgentModelLongMessagePromptOptimization.prepare(
        originalText = "original request",
        enabled = true,
        threshold = 6,
        previousAttempted = false,
        previousOptimizedPrompt = null,
        composePrompt = ::compose,
        optimize = { output },
        ensureActive = {},
    )

    private fun compose(text: String) = "[$text]"
}
