package io.github.mangi.nexo.agent.model

import com.sun.net.httpserver.HttpServer
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeBackend
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeMetrics
import java.net.InetSocketAddress
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentModelFailureRetryAfterTest {
    @Test
    fun retryableRateLimitPreservesTheServerDelay() {
        val failure = AgentModelFailure.http(429, "{}", retryAfter = " 17 ")

        assertTrue(failure.retryable)
        assertEquals(17_000L, failure.retryAfterMs)
        assertEquals(0L, AgentModelFailure.http(429, "{}", retryAfter = "0").retryAfterMs)
        assertEquals(300_000L, AgentModelFailure.http(429, "{}", retryAfter = "300").retryAfterMs)
        assertEquals(Long.MAX_VALUE, AgentModelFailure.http(429, "{}", retryAfter = "9223372036854775807").retryAfterMs)
        assertEquals(Long.MAX_VALUE, AgentModelFailure.http(429, "{}", retryAfter = "92233720368547758070").retryAfterMs)
    }

    @Test
    fun malformedHintsKeepTheDefaultTransientRateLimitBehavior() {
        for (header in listOf(null, "", "-1", "+1", "2.5", "soon", "1, 2")) {
            val failure = AgentModelFailure.http(429, "{}", retryAfter = header)
            assertTrue(failure.retryable)
            assertNull(failure.retryAfterMs)
        }
    }

    @Test
    fun hintsDoNotMakeQuotaErrorsOrOtherStatusesIntoTransientRateLimits() {
        val quota = AgentModelFailure.http(429, """{"error":{"code":"insufficient_quota"}}""", retryAfter = "1")

        assertFalse(quota.retryable)
        assertNull(quota.retryAfterMs)
        // A service outage can carry Retry-After without becoming a rate-limit error.
        val unavailable = AgentModelFailure.http(503, "{}", retryAfter = "1")
        assertEquals("HTTP_503", unavailable.code)
        assertTrue(unavailable.retryable)
        assertEquals(1_000L, unavailable.retryAfterMs)
        assertNull(AgentModelFailure.http(503, "{}", retryAfter = "invalid").retryAfterMs)
        for (status in listOf(500, 502, 504, 529, 599)) {
            assertEquals(1_000L, AgentModelFailure.http(status, "{}", retryAfter = "1").retryAfterMs)
        }
        assertNull(AgentModelFailure.http(408, "{}", retryAfter = "1").retryAfterMs)
        val permanent = AgentModelFailure.http(503, """{"error":{"code":"insufficient_quota"}}""", retryAfter = "1")
        assertFalse(permanent.retryable)
        assertNull(permanent.retryAfterMs)
    }

    @Test
    fun openAiHttpProvidersPassTheRateLimitHeaderToTheFailure() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            exchange.responseHeaders.add("Retry-After", "17")
            exchange.sendResponseHeaders(429, -1)
            exchange.close()
        }
        server.start()
        try {
            val request = ProviderRequest(
                config = ModelConfig(
                    providerSourceType = "custom",
                    baseUrl = "http://127.0.0.1:${server.address.port}",
                    apiKey = "test-key",
                    model = "test-model",
                    systemPrompt = "",
                ),
                messages = JSONArray().put(JSONObject().put("role", "user").put("content", "hi")),
                tools = JSONArray(),
            )
            val providers = listOf(
                OpenAiChatCompletionsProvider to OpenAiEndpointMode.CHAT_COMPLETIONS,
                OpenAiResponsesProvider to OpenAiEndpointMode.RESPONSES,
            )
            for ((provider, mode) in providers) {
                val configured = request.copy(config = request.config.copy(openAiEndpointMode = mode))
                val failure = runCatching { provider.complete(configured, AgentRunController()) }.exceptionOrNull()
                assertTrue(failure.toString(), failure is AgentModelFailure)
                assertEquals(17_000L, (failure as AgentModelFailure).retryAfterMs)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun wrappingForLocalRuntimePreservesTheServerDelay() {
        val failure = AgentModelFailure.http(429, "{}", retryAfter = "17")
        val metrics = LocalRuntimeMetrics(LocalRuntimeBackend.CPU, "test", "test-model")

        assertEquals(failure.retryAfterMs, failure.withLocalRuntime(metrics).retryAfterMs)
    }
}
