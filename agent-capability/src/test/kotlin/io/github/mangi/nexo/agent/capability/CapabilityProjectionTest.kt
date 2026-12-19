package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.agent.connector.SavedConnectorConfig
import io.github.mangi.nexo.agent.plugin2.Plugin2Record
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CapabilityProjectionTest {
    private fun registry(available: (ApiConnectorDefinition) -> Boolean) = UnifiedCapabilityBusRegistry(
        hasSecret = { false },
        secretRevision = { error("unrelated credential slot") },
        mcpServersProvider = {
            listOf(
                McpServerSetting("one", "web", "https://user:private@example.com:8443/private?k=private#private"),
                McpServerSetting("two", "local", "", transportType = McpTransportType.STDIO,
                    stdioCommand = "cmd --token private", launchCommand = "run private"),
            )
        },
        apiConnectorsProvider = {
            listOf(ApiConnectorDefinition("api", "test", baseUrl = "https://example.org/private",
                authType = ApiConnectorAuthType.WEB_SESSION, vaultEntryId = "private"),
                ApiConnectorDefinition("oauth", "oauth", baseUrl = "https://example.org/oauth",
                    authType = ApiConnectorAuthType.OAUTH2))
        },
        savedConnectorsProvider = {
            listOf(
                SavedConnectorConfig("s", "socket", "unix_socket", socketPath = "/private"),
                SavedConnectorConfig("w", "websocket", "websocket", "wss://host.org/private", vaultEntryId = "private"),
            )
        },
        pluginInventoryProvider = { emptyList<Plugin2Record>() to false },
        mailRegistrations = { emptyList() },
        driveRegistrations = { emptyList() },
        pluginToolName = { _, _ -> error("unexpected plugin") },
        apiToolName = { _, _ -> error("unexpected tool") },
        apiCredentialAvailable = available,
        vaultMatches = { _, _ -> false },
    )

    @Test fun summariesNeverExposeCommandsPathsOrCredentialMaterial() = runBlocking {
        val rows = registry { false }.registrationsSuspend()
        assertEquals(6, rows.size)
        assertEquals("https://example.com:8443", rows.single { it.registrationId == "mcp:one" }.endpointSummary)
        assertEquals("stdio", rows.single { it.registrationId == "mcp:two" }.endpointSummary)
        assertFalse(UnifiedCapabilityBusRegistry.listToJson(rows).toString().contains("private"))
    }

    @Test fun vaultAndOAuthStatusUseTheBoundProvider() = runBlocking {
        val rows = registry { it.authType == ApiConnectorAuthType.OAUTH2 }.registrationsSuspend().associateBy { it.registrationId }
        for (id in listOf("openapi:api", "connector:w")) {
            assertFalse(rows.getValue(id).readyForDispatch)
            assertEquals(UnifiedCapabilityRegistration.HEALTH_NEEDS_AUTH, rows.getValue(id).healthStatus)
        }
        assertTrue(rows.getValue("openapi:oauth").readyForDispatch)
    }

    @Test fun cancellationDuringCredentialProjectionIsPropagated() {
        assertThrows(CancellationException::class.java) {
            runBlocking { registry { throw CancellationException("stop") }.registrationsSuspend() }
        }
    }
}
