package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.runtime.AgentRunController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException

class AgentModelRetryTest {
    @Test
    fun missingLanPermissionStopsModelRetriesUntilTheUserCanGrantIt() {
        val noRetry = AgentModelRetry { _, _ -> fail("Permission failures must not retry") }
        var calls = 0
        val source = io.github.mangi.nexo.agent.device.LocalNetworkAccessException("Grant LAN permission")
        val result = assertThrows(AgentModelFailure::class.java) {
            complete(noRetry, provider { _, _ -> calls++; throw source })
        }
        assertEquals(1, calls)
        assertEquals("LOCAL_NETWORK_PERMISSION_REQUIRED", result.code)
        assertFalse(result.retryable)
        assertEquals(source.message, result.message)
    }
    @Test
    fun promptOptimizationDoesNotResendOnTransientFailure() {
        val noRetry = AgentModelRetry { _, _ -> fail("The original prompt should be used after a failure") }
        var calls = 0
        val result = assertThrows(AgentModelFailure::class.java) {
            complete(noRetry, provider { _, _ -> calls++; throw SocketTimeoutException() },
                purpose = ProviderRequestPurpose.PROMPT_OPTIMIZATION)
        }
        assertEquals(1, calls)
        assertEquals("MODEL_TIMEOUT", result.code)
    }

    @Test
    fun retriesAreBoundedAndBackoffIsPerModelRound() {
        val delays = mutableListOf<Long>()
        val retry = AgentModelRetry { _, delay -> delays += delay }
        var calls = 0
        val failure = assertThrows(AgentModelFailure::class.java) {
            complete(retry, provider { _, _ -> calls++; throw SocketTimeoutException("timeout") })
        }
        assertEquals(2, calls)
        assertEquals(listOf(2_000L), delays)
        assertTrue(failure.message.orEmpty().contains("已重试 1 次"))
        delays.clear()
        calls = 0
        val result = complete(retry, provider { _, _ ->
            if (calls++ == 0) throw IOException("connection reset")
            response()
        })
        assertEquals(2, result.round)
        assertEquals(listOf(2_000L), delays)
    }

    @Test
    fun switchingToALowerRetryLimitStopsAtTheCurrentAttempt() {
        var calls = 0
        val delays = mutableListOf<Long>()
        val failure = assertThrows(AgentModelFailure::class.java) {
            complete(AgentModelRetry { _, delay -> delays += delay }, provider { _, _ ->
                when (++calls) {
                    1, 2 -> throw AgentModelFailure.http(503, "")
                    3 -> throw SocketTimeoutException("timeout")
                    else -> error("The timeout must stop this request")
                }
            })
        }
        assertEquals("MODEL_TIMEOUT", failure.code)
        assertTrue(failure.message.orEmpty().contains("已重试 2 次"))
        assertEquals(listOf(2_000L, 4_000L), delays)
        assertEquals(3, calls)
    }

    @Test
    fun cancellationDuringBackoffStopsBeforeAnotherRequest() {
        val controller = AgentRunController()
        var calls = 0
        assertThrows(AgentRunCancelledException::class.java) {
            complete(
                AgentModelRetry { control, _ -> control.cancel() },
                provider { _, _ -> calls++; throw SocketTimeoutException() },
                controller,
            )
        }
        assertEquals(1, calls)
    }

    @Test
    fun callbackFailuresAndHostedToolFailuresDoNotReplayProvider() {
        val noRetry = AgentModelRetry { _, _ -> fail("不应重试") }
        val callbackFailure = IOException("checkpoint write failed")
        val thrown = assertThrows(IOException::class.java) {
            complete(noRetry, provider { _, emit ->
                emit(ProviderEvent.RequestStarted)
                response()
            }, onProviderEvent = { _, _ -> throw callbackFailure })
        }
        assertSame(callbackFailure, thrown)
        assertThrows(AgentModelFailure::class.java) {
            complete(noRetry, provider { _, emit ->
                emit(ProviderEvent.HostedToolStarted("search-1", "web_search"))
                throw SocketTimeoutException()
            })
        }
    }

    @Test
    fun classifiesTransientFailuresWithoutRetryingPermanentFailures() {
        for (status in listOf(408, 429, 500, 502, 503, 504, 529)) {
            assertTrue(AgentModelFailure.http(status, "").retryable)
        }
        for (status in listOf(400, 401, 403, 404)) {
            assertFalse(AgentModelFailure.http(status, "").retryable)
        }
        assertFalse(AgentModelFailure.http(429, """{"error":{"code":"insufficient_quota"}}""").retryable)
        assertNull(AgentModelFailure.transport(SSLHandshakeException("certificate")))
        assertNull(AgentModelFailure.transport(org.json.JSONException("invalid JSON")))
        assertTrue(AgentModelFailure.stream(JSONObject().put("type", "overloaded_error"), "过载").retryable)
        assertFalse(AgentModelFailure.stream(JSONObject().put("type", "authentication_error"), "认证失败").retryable)
        assertFalse(AgentModelFailure.http(503, "secret request text").message.orEmpty().contains("secret"))
    }

    private fun complete(
        retry: AgentModelRetry,
        provider: AgentProviderClient,
        controller: AgentRunController = AgentRunController(),
        onProviderEvent: (Int, ProviderEvent) -> Unit = { _, _ -> },
        purpose: ProviderRequestPurpose = ProviderRequestPurpose.CHAT,
    ) = kotlinx.coroutines.runBlocking {
        retry.complete(
            initialRound = 1,
            request = ProviderRequest(
                ModelConfig(baseUrl = "https://example.invalid", apiKey = "test-key", model = "test-model", systemPrompt = ""),
                JSONArray(), JSONArray(), purpose = purpose,
            ),
            provider = provider,
            controller = controller,
            onEvent = {},
            onProviderEvent = onProviderEvent,
            discardAttemptReasoning = {},
        )
    }

    private fun response() = ProviderResponse(JSONObject().put("content", "完成").put("finish_reason", "stop"))

    private fun provider(action: (ProviderRequest, (ProviderEvent) -> Unit) -> ProviderResponse) =
        object : AgentProviderClient {
            override val id = "test"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, true, true, false, false, false)
            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ) = action(request, onEvent)
        }
}
