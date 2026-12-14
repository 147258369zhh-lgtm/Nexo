package io.github.zhh_lgtm.nexo.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class RunModelRoundTest {
    private val overflow = IllegalStateException("fixture capacity failure")

    @Test fun compactionRebuildsRequestAndKeepsOriginalObservationUntilTheRoundCompletes() {
        val owner = RunModelRound()
        val trace = mutableListOf<String>()
        var prompt = "first"
        val completion = owner.complete(
            initialRound = 7,
            allowsContextRecovery = true,
            prepare = { prompt.also { trace += "prepare:$it" } },
            attempt = { round, request, observations ->
                trace += "request:$round"
                observations.attemptStarted()
                if (request == "first") {
                    observations.observeInputTokens(200)
                    throw overflow
                }
                observations.observeInputTokens(80)
                observations.observeInputTokens(null)
                "answer"
            },
            isContextOverflow = { it === overflow },
            discardAttemptReasoning = { trace += "discard reasoning" },
            compact = { trace += "compact"; prompt = "compacted" },
            discardTransientObservation = { trace += "discard observation" },
        )
        assertEquals("answer", completion.response)
        assertEquals(80, completion.inputTokens)
        assertEquals(listOf("prepare:first", "request:7", "discard reasoning", "compact", "prepare:compacted", "request:8", "discard observation"), trace)
    }

    @Test fun atMostTwoOverflowRecoveriesAreAllowedAcrossTheWholeRun() {
        val owner = RunModelRound()
        var attempts = 0
        var compactions = 0
        fun complete() = owner.complete(
            initialRound = 1,
            allowsContextRecovery = true,
            prepare = { Unit },
            attempt = { _, _, _ ->
                attempts++
                when (attempts) {
                    2 -> "first turn"
                    4 -> "second turn"
                    else -> throw overflow
                }
            },
            isContextOverflow = { it === overflow },
            discardAttemptReasoning = {},
            compact = { compactions++ },
            discardTransientObservation = {},
        )
        assertEquals("first turn", complete().response)
        assertEquals("second turn", complete().response)
        assertSame(overflow, assertThrows(IllegalStateException::class.java) { complete() })
        assertEquals(2, compactions)
        assertEquals(5, attempts)
    }

    @Test fun emittedOutputHostedToolsAndDisallowedPurposePreventRecovery() {
        for (boundary in listOf("output", "hosted", "purpose")) {
            val owner = RunModelRound()
            var cleanups = 0
            val failure = assertThrows(IllegalStateException::class.java) {
                owner.complete(
                    initialRound = 1,
                    allowsContextRecovery = boundary != "purpose",
                    prepare = { Unit },
                    attempt = { _, _, observations ->
                        if (boundary == "output") observations.modelOutputStarted()
                        if (boundary == "hosted") observations.hostedToolStarted()
                        throw overflow
                    },
                    isContextOverflow = { it === overflow },
                    discardAttemptReasoning = { error("unexpected reset for $boundary") },
                    compact = { error("unexpected recovery for $boundary") },
                    discardTransientObservation = { cleanups++ },
                )
            }
            assertSame(overflow, failure)
            assertEquals(1, cleanups)
        }
    }

    @Test fun localEffectInEarlierRoundStillAllowsReactiveOverflowCompaction() {
        val owner = RunModelRound()
        owner.localEffectStarted()
        var prompt = "oversized-after-local-write"
        var compactions = 0
        val completion = owner.complete(
            initialRound = 2,
            allowsContextRecovery = true,
            prepare = { prompt },
            attempt = { _, request, observations ->
                observations.attemptStarted()
                if (request == "oversized-after-local-write") throw overflow
                "recovered-after-write"
            },
            isContextOverflow = { it === overflow },
            discardAttemptReasoning = {},
            compact = {
                compactions++
                prompt = "compacted-after-local-write"
            },
            discardTransientObservation = {},
        )
        assertEquals("recovered-after-write", completion.response)
        assertEquals(1, compactions)
    }

    @Test fun providerRetryClearsPreviousUsageWithoutClearingOutputEvidence() {
        val owner = RunModelRound()
        val completion = owner.complete(
            initialRound = 1,
            allowsContextRecovery = true,
            prepare = { Unit },
            attempt = { _, _, observations ->
                observations.attemptStarted()
                observations.observeInputTokens(100)
                observations.attemptStarted()
                "answer"
            },
            isContextOverflow = { false },
            discardAttemptReasoning = {},
            compact = { error("unexpected recovery") },
            discardTransientObservation = {},
        )
        assertNull(completion.inputTokens)
        val failure = assertThrows(IllegalStateException::class.java) {
            owner.complete(
                initialRound = 2,
                allowsContextRecovery = true,
                prepare = { Unit },
                attempt = { _, _, observations ->
                    observations.attemptStarted()
                    observations.modelOutputStarted()
                    observations.attemptStarted()
                    throw overflow
                },
                isContextOverflow = { it === overflow },
                discardAttemptReasoning = {},
                compact = { error("attempt reset must not erase output evidence") },
                discardTransientObservation = {},
            )
        }
        assertSame(overflow, failure)
    }
}
