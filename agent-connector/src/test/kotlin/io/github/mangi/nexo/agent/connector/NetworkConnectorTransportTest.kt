package io.github.mangi.nexo.agent.connector

import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NetworkConnectorTransportTest {
    private val client = OkHttpClient()
    private val security = ConnectorSecurityManager()
    private val request = ConnectorInvocation("request", JSONObject().put("confirmed", true))

    @Test fun boundRequestsNeverFallBackToBearerOrAllowCaseVariantOverrides() = runBlocking {
        val url = "https://example.invalid/"
        networkConnectorTransport("rest", url, "stale", security, client, true) { emptyMap() }.use {
            assertEquals("VAULT_CREDENTIAL_MISSING", runCatching { it.invoke(request) }.exceptionOrNull()?.message)
        }
        networkConnectorTransport("rest", url, "stale", security, client, true) {
            mapOf("authorization" to "Bearer bound")
        }.use {
            assertEquals("VAULT_CREDENTIAL_CONFLICT", runCatching { it.invoke(request) }.exceptionOrNull()?.message)
        }
        networkConnectorTransport("rest", url, null, security, client, true) {
            mapOf("X-Key" to "bound")
        }.use {
            request.arguments.put("headers", JSONObject().put("x-KEY", "other"))
            assertEquals("VAULT_CREDENTIAL_CONFLICT", runCatching { it.invoke(request) }.exceptionOrNull()?.message)
        }
    }

    @Test fun cancelledRestAndSocketProbesNeverReturnHealth() = runBlocking {
        val probes = listOf(
            RestConnectorTransport("https://example.invalid", null, security, client),
            UnixSocketConnectorTransport("/tmp/offline", security),
        )
        for (probe in probes) {
            var failure: Throwable? = null
            launch {
                cancel()
                failure = runCatching { probe.probe() }.exceptionOrNull()
            }.join()
            assertTrue(probe.descriptor.name, failure is CancellationException)
        }
    }

    @Test fun interruptedCredentialReadsAreNotReportedAsOrdinaryProbeErrors() = runBlocking {
        for (protocol in listOf("jsonrpc", "graphql", "sse", "websocket")) {
            val endpoint = if (protocol == "websocket") "wss://example.invalid" else "https://example.invalid"
            networkConnectorTransport(protocol, endpoint, null, security, client, true) {
                throw CancellationException("credential retrieval stopped")
            }.use {
                assertTrue(protocol, runCatching { it.probe() }.exceptionOrNull() is CancellationException)
            }
        }
    }
}
