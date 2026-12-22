package io.github.mangi.nexo.agent.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ModelRequestRetryTest {
    @Test fun ioStopSignalIsNotClassifiedAsANetworkRetry() = runBlocking {
        class Stop : java.io.IOException(), io.github.zhh_lgtm.nexo.run.RunStopSignal
        val failure = runCatching { runRelay { _, _ -> throw Stop() } }.exceptionOrNull()
        assertTrue(failure is Stop)
    }

    @Test fun nestedTransportFallbackAndModelRetryShareATaskAllowance() = runBlocking {
        var extra = 0
        var sent = 0
        val failure = failure {
            ModelRequestRetry.complete(
                initialRound = 1, purpose = ProviderRequestPurpose.CHAT,
                useRelayEmptyCompletionHandling = { false }, throwIfCancelled = {}, waitBeforeRetry = {},
                onRoundStarted = {}, onRetryScheduled = {}, onProviderEvent = { _, _ -> }, discardAttemptReasoning = {},
                reserveRetry = {
                    if (extra == 2) throw AgentModelFailure("MODEL_RETRY_LIMIT", false, "上限")
                    extra++
                },
            ) { _, emit ->
                emit(ProviderEvent.RequestStarted)
                sent++
                emit(ProviderEvent.RequestStarted)
                sent++
                throw AgentModelFailure.http(503, "")
            }
        }
        assertEquals(2, extra)
        assertEquals(3, sent)
        assertEquals("MODEL_RETRY_LIMIT", failure.code)
    }

    @Test fun secondTransportAfterOutputIsRejectedBeforeItCanBeSent() = runBlocking {
        val failure = failure {
            runRelay { _, emit ->
                emit(ProviderEvent.RequestStarted)
                emit(ProviderEvent.BlockDelta(AssistantBlockKind.TEXT, 0, "partial"))
                emit(ProviderEvent.RequestStarted)
                error("must stop")
            }
        }
        assertEquals("MODEL_REPLAY_BLOCKED", failure.code)
        assertEquals(95000L, AgentModelFailure.http(503, "", retryAfter = "95").retryAfterMs)
    }

    @Test fun transportCutAfterPartialContentDoesNotReplay() = runBlocking {
        var attempts = 0
        val failure = failure {
            runRelay { _, emit ->
                attempts++
                emit(ProviderEvent.RequestStarted)
                emit(ProviderEvent.BlockDelta(AssistantBlockKind.TEXT, 0, "partial"))
                throw java.io.EOFException()
            }
        }
        assertEquals(1, attempts)
        assertFalse(failure.retryable)
    }

    @Test fun idleRelayRetriesOnceAndReportsTheRetryBeforeDiscardAndNextAttempt() = runBlocking {
        val trace = mutableListOf<String>()
        val answer = response("ok")
        val result = ModelRequestRetry.complete(
            initialRound = 8,
            purpose = ProviderRequestPurpose.CHAT,
            useRelayEmptyCompletionHandling = { true },
            throwIfCancelled = {},
            waitBeforeRetry = { trace += "wait:$it" },
            onRoundStarted = { trace += "round:$it" },
            onRetryScheduled = { trace += "retry:${it.round}:${it.retry}:${it.maxRetries}:${it.code}" },
            onProviderEvent = { round, event ->
                if (event == ProviderEvent.RequestStarted) trace += "sent:$round"
            },
            discardAttemptReasoning = { trace += "discard" },
        ) { options, emit ->
            assertFalse(options.adaptiveThinking)
            emit(ProviderEvent.RequestStarted)
            emit(ProviderEvent.ResponseHeaders(200))
            if (options.emptyCompletionReplay) answer else response()
        }

        assertSame(answer, result.response)
        assertEquals(9, result.round)
        assertEquals(
            listOf("round:8", "sent:8", "retry:8:1:1:MODEL_EMPTY_RESPONSE", "wait:2000", "discard", "round:9", "sent:9"),
            trace,
        )
    }

    @Test fun relayWithAnInnerTransportRetryCannotReplayTheLogicalRequest() = runBlocking {
        var attempts = 0
        val failure = failure {
            runRelay { _, emit ->
                attempts++
                emit(ProviderEvent.RequestStarted)
                emit(ProviderEvent.ResponseHeaders(503))
                emit(ProviderEvent.RequestStarted)
                emit(ProviderEvent.ResponseHeaders(200))
                response()
            }
        }
        assertEquals(1, attempts)
        assertEquals("MODEL_EMPTY_RESPONSE", failure.code)
        assertFalse(failure.retryable)
    }

    @Test fun explicitContentFilterOutranksAnOtherwiseRetryableFailure() = runBlocking {
        var attempts = 0
        val failure = failure {
            runRelay { _, emit ->
                attempts++
                emit(ProviderEvent.RequestStarted)
                emit(ProviderEvent.ResponseHeaders(200))
                emit(ProviderEvent.Completed("refusal"))
                throw AgentModelFailure.http(503, "")
            }
        }
        assertEquals(1, attempts)
        assertEquals("MODEL_CONTENT_FILTER", failure.code)
        assertFalse(failure.retryable)
    }

    @Test fun relayScopeDoesNotIncludeOfficialHostsOtherPurposesOrEndpoints() {
        fun eligible(
            url: String = "https://relay.example.invalid",
            auth: Boolean = true,
            purpose: ProviderRequestPurpose = ProviderRequestPurpose.CHAT,
            endpoint: EndpointKind = EndpointKind.ANTHROPIC_MESSAGES,
        ) = RelayEmptyCompletion.appliesTo(purpose, auth, "claude-opus-5-5", "custom-relay", url, endpoint)

        assertTrue(eligible())
        assertTrue(eligible(endpoint = EndpointKind.RESPONSES))
        assertFalse(eligible(endpoint = EndpointKind.CHAT_COMPLETIONS))
        assertFalse(eligible(purpose = ProviderRequestPurpose.FALLBACK))
        assertFalse(eligible(auth = false))
        for (host in listOf("api.anthropic.com", "API.OPENAI.COM", "chatgpt.com")) {
            assertFalse(eligible(url = "https://$host/v1/messages"))
        }
    }

    @Test fun thinkingSignalsBypassRelayEmptyReplay() = runBlocking {
        for (event in listOf(
            ProviderEvent.BlockDelta(AssistantBlockKind.THINKING, 0, "thinking"),
            ProviderEvent.BlockEnd(AssistantBlockKind.THINKING, 0, content = "thinking"),
            ProviderEvent.Usage(io.github.mangi.nexo.agent.runtime.AgentTokenUsage(reasoningTokens = 2)),
        )) {
            var attempts = 0
            val result = runRelay { _, emit ->
                attempts++
                emit(ProviderEvent.RequestStarted)
                emit(ProviderEvent.ResponseHeaders(200))
                emit(event)
                response()
            }
            assertEquals(1, attempts)
            assertEquals(1, result.round)
        }
    }

    @Test fun emptyThinkingEventsDoNotBypassRelayEmptyReplay() = runBlocking {
        for (event in listOf(
            ProviderEvent.BlockStart(AssistantBlockKind.THINKING, 0),
            ProviderEvent.BlockDelta(AssistantBlockKind.THINKING, 0, " "),
            ProviderEvent.BlockEnd(AssistantBlockKind.THINKING, 0),
        )) {
            var attempts = 0
            var retries = 0
            val answer = response("answer")
            val result = ModelRequestRetry.complete(
                initialRound = 1,
                purpose = ProviderRequestPurpose.CHAT,
                useRelayEmptyCompletionHandling = { true },
                throwIfCancelled = {},
                waitBeforeRetry = { assertEquals(2_000L, it) },
                onRoundStarted = {},
                onRetryScheduled = {
                    assertEquals("MODEL_EMPTY_RESPONSE", it.code)
                    assertEquals(1, it.retry)
                    retries++
                },
                onProviderEvent = { _, _ -> },
                discardAttemptReasoning = {},
            ) { options, emit ->
                attempts++
                emit(ProviderEvent.RequestStarted)
                emit(ProviderEvent.ResponseHeaders(200))
                emit(event)
                if (options.emptyCompletionReplay) answer else response()
            }
            assertSame(answer, result.response)
            assertEquals(1, retries)
            assertEquals(2, attempts)
            assertEquals(2, result.round)
        }
    }

    @Test fun recoveryRequestBypassesRelayEmptyReplay() = runBlocking {
        var attempts = 0
        ModelRequestRetry.complete(
            initialRound = 3, purpose = ProviderRequestPurpose.CHAT, thinkingRecovery = true,
            useRelayEmptyCompletionHandling = { true }, throwIfCancelled = {}, waitBeforeRetry = {},
            onRoundStarted = {}, onRetryScheduled = { error("unexpected retry") },
            onProviderEvent = { _, _ -> }, discardAttemptReasoning = {},
        ) { _, emit ->
            attempts++
            emit(ProviderEvent.RequestStarted)
            emit(ProviderEvent.ResponseHeaders(200))
            response()
        }
        assertEquals(1, attempts)
    }

    private fun failure(block: suspend () -> Unit): AgentModelFailure = runBlocking {
        val thrown = runCatching { block() }.exceptionOrNull()
        assertTrue("expected AgentModelFailure, got $thrown", thrown is AgentModelFailure)
        thrown as AgentModelFailure
    }

    private suspend fun runRelay(attempt: (ModelRequestRetry.AttemptOptions, (ProviderEvent) -> Unit) -> ProviderResponse) =
        ModelRequestRetry.complete(
            initialRound = 1,
            purpose = ProviderRequestPurpose.CHAT,
            useRelayEmptyCompletionHandling = { true },
            throwIfCancelled = {},
            waitBeforeRetry = { error("unexpected retry delay") },
            onRoundStarted = {},
            onRetryScheduled = { error("unexpected retry") },
            onProviderEvent = { _, _ -> },
            discardAttemptReasoning = {},
            completeAttempt = attempt,
        )

    private fun response(text: String = "") =
        ProviderResponse(JSONObject().put("content", text).put("finish_reason", "end_turn"))
}
