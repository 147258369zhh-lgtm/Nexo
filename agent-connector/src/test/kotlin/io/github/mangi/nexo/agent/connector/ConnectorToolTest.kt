package io.github.mangi.nexo.agent.connector

import io.github.zhh_lgtm.nexo.run.RunCancellationHandle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ConnectorToolTest {
    private class Owner : RunCancellationHandle {
        var close: (() -> Unit)? = null
        var cancelled = false

        override fun registerCancel(cancel: () -> Unit): AutoCloseable {
            close = cancel
            return AutoCloseable { close = null }
        }

        override fun throwIfCancelled() {
            if (cancelled) throw CancellationException("stopped")
        }
    }

    private class Transport(private val onProbe: () -> Unit) : ConnectorTransport {
        override val descriptor = ConnectorDescriptor("test", "test", ConnectorKind.REST, "rest", emptyList())
        var invocation: ConnectorInvocation? = null
        var closed = false

        override suspend fun probe(): ConnectorHealth {
            onProbe()
            return ConnectorHealth(true, "ready")
        }

        override suspend fun invoke(request: ConnectorInvocation): ConnectorResult {
            invocation = request
            return ConnectorResult(JSONObject())
        }

        override fun close() { closed = true }
    }

    @Test fun denialUsesCapturedOwnerButChecksGateAfterProbe() = runBlocking {
        val owner = Owner()
        var current = owner
        var toolName: String? = "connector_call"
        val transport = Transport {
            assertNotNull(owner.close)
            toolName = null
            current = Owner()
        }
        val arguments = JSONObject().put("confirmed", true)
        val tool = ConnectorTool(
            requests = { "rest" to transport },
            currentController = { current },
            currentTool = { toolName },
            authorize = { captured, protocol, capability, raw ->
                assertSame(owner, captured)
                assertEquals("rest", protocol)
                assertEquals("request", capability)
                assertSame(arguments, raw)
                false
            },
        )
        val failure = runCatching { tool.execute(arguments) }.exceptionOrNull()
        assertEquals("用户未批准连接操作", failure?.message)
        assertNull(transport.invocation)
        assertNull(owner.close)
        assertTrue(transport.closed)
    }

    @Test fun cancellationDuringProbeNeverReachesApprovalOrInvoke() = runBlocking {
        val owner = Owner()
        val transport = Transport {
            owner.cancelled = true
            checkNotNull(owner.close).invoke()
        }
        val tool = ConnectorTool(
            requests = { "rest" to transport },
            currentController = { owner },
            currentTool = { error("cancelled") },
            authorize = { _, _, _, _ -> error("cancelled") },
        )
        assertTrue(runCatching { tool.execute(JSONObject()) }.exceptionOrNull() is CancellationException)
        assertNull(transport.invocation)
        assertTrue(transport.closed)
        assertNull(owner.close)
    }

    @Test fun approvedToolConfirmsTheOperationWithoutForwardingConnectionFields() = runBlocking {
        val transport = Transport {}
        val tool = ConnectorTool(
            requests = { "rest" to transport },
            currentController = { Owner() },
            currentTool = { "connector_call" },
            authorize = { _, _, _, _ -> error("duplicate prompt") },
        )
        val result = tool.execute(JSONObject().put("token", "fixture").put("vault_entry_id", "entry").put("method", "GET"))
        assertTrue(result.getBoolean("ok"))
        val sent = checkNotNull(transport.invocation).arguments
        assertEquals("GET", sent.getString("method"))
        assertTrue(sent.getBoolean("confirmed"))
        assertFalse(sent.has("token"))
        assertFalse(sent.has("vault_entry_id"))
        assertTrue(transport.closed)
    }

    @Test fun changingProtocolPreservesIdentityButClearsInapplicableFields() {
        val original = SavedConnectorConfig("id", "old", "rest", "url", enabled = false,
            credentialRevision = 3, configurationRevision = 5, vaultEntryId = "entry")
        val (local, token) = connectorDraft(original, "new", "unix_socket", "url", "socket", "entry", "value")
        assertEquals(original.copy(name = "new", protocol = "unix_socket", endpoint = "",
            socketPath = "socket", vaultEntryId = null), local)
        assertNull(token)
        val (remote, secret) = connectorDraft(null, "new", "rest", "url", "socket", "entry", " value ")
        assertEquals(SavedConnectorConfig("", "new", "rest", "url", vaultEntryId = "entry"), remote)
        assertEquals(" value ", secret)
    }
}
