package io.github.mangi.nexo.fork.tasks

import io.github.zhh_lgtm.nexo.kernel.api.CapabilityAuthMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class DeterministicCapabilityActionsTest {
    private val step = WorkflowStep(
        "step", WorkflowStepKind.CAPABILITY, "Read", capabilityId = "mcp:test", cliAction = "read",
    )
    private val target = UnifiedCapabilityRegistration(
        "mcp:test", CapabilityBusKind.MCP_HTTP, "Test", "mcp", CapabilityAuthMode.NONE,
        enabled = true, credentialConfigured = true,
    )
    private val registry = object : CliBridgeRegistry {
        override fun register(handler: CliBridgeHandler) = error("not used")
        override fun unregister(namespace: String) = false
        override fun listCommands() = emptyList<CliBridgeCommand>()
        override fun resolve(namespace: String): CliBridgeHandler? = null
    }
    private var closed = 0
    private class Stopped : IllegalStateException(), RunStopSignal

    private fun actions(
        registration: UnifiedCapabilityRegistration = target,
        connector: suspend (JSONObject) -> JSONObject = { error("unexpected connector") },
        invoke: suspend (String) -> Pair<String, String>? = { error("unexpected host") },
    ) = DeterministicCapabilityActions<AutoCloseable>(
        cliRegistry = registry,
        registration = { registration },
        metadata = { JSONObject().put("id", it.registrationId) },
        route = { _, _, args -> args },
        pluginInvoker = { _, _, _, _ -> throw IllegalArgumentException("denied") },
        pluginDenial = { "DENIED" },
        genericConnectorInvoker = connector,
        openHost = { AutoCloseable { closed++ } },
        invokeHost = { id, _, _, _ -> invoke(id) },
    )

    @Test fun controlSignalsEscapeAndAlwaysReleaseTheSelectedHost() = runBlocking {
        for (signal in listOf(CancellationException("cancel"), Stopped())) {
            val actions = actions { id ->
                assertEquals("det-cap-run-step", id)
                throw signal
            }
            val failure = runCatching { actions.executeCapability(step, JSONObject(), "run") }.exceptionOrNull()
            assertSame(signal, failure)
        }
        assertEquals(2, closed)
    }

    @Test fun failedHostPayloadAndPluginDenialKeepTheirCodes() = runBlocking {
        val host = actions { "tool" to """{"ok":false,"code":"REJECTED","error":"no"}""" }
        val failure = host.executeCapability(step, JSONObject(), "run") as AgentTaskExecutionResult.Failed
        assertEquals("REJECTED", failure.code)
        assertEquals("no", failure.message)
        assertEquals(1, closed)
        val plugin = actions(target.copy(kind = CapabilityBusKind.PLUGIN2))
        val denied = plugin.executeCapability(step, JSONObject(), "run") as AgentTaskExecutionResult.Failed
        assertEquals("DENIED", denied.code)
        assertEquals(1, closed)
    }

    @Test fun connectorFillsOnlyMissingFieldsAndNeverMutatesInput() = runBlocking {
        val connector = actions(
            registration = target.copy(
                kind = CapabilityBusKind.GENERIC_CONNECTOR,
                metadata = mapOf("protocol" to "default"),
            ),
            connector = { it.put("ok", true) },
        )
        val input = JSONObject().put("protocol", "explicit")
        val result = connector.executeCapability(step, input, "run") as AgentTaskExecutionResult.Succeeded
        val payload = JSONObject(result.output)
        assertEquals("read", payload.getString("capability"))
        assertEquals("explicit", payload.getString("protocol"))
        assertEquals(1, input.length())
        assertEquals(0, closed)
    }
}
