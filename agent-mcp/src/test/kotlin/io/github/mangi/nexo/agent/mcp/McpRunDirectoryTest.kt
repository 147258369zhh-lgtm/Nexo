package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.data.model.McpProtocolMode
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpToolDefinition
import io.github.mangi.nexo.data.repository.McpConnectionSnapshot
import io.github.mangi.nexo.data.repository.McpConnections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class McpRunDirectoryTest {
    private val definition = McpToolDefinition("lookup", inputSchemaJson = "{}")
    private val server = McpServerSetting(
        "one", "One", "https://one.invalid", tools = listOf(definition),
        enabledToolNames = setOf(definition.name), lastProtocolVersion = McpProtocolMode.LEGACY,
    )
    @Test fun offlineDesktopPresetsNeverRequestCredentialsOrDiscovery() = runBlocking {
        val desktop = server.copy(
            id = McpPresetServerIds.newId("playwright"),
            transportType = io.github.mangi.nexo.data.model.McpTransportType.STDIO,
        )
        val offline = object : McpConnections by store {
            override suspend fun enabledServers() = listOf(desktop)
            override suspend fun connectionSnapshot(id: String): McpConnectionSnapshot = error("secret read")
        }
        assertTrue(McpRunDirectory.load(offline, operations).tools.isEmpty())
    }

    private val tool = McpRunTool("lookup", server, definition, null)
    private var current = McpConnectionSnapshot(server, null, null)
    private var unavailable: Exception? = null
    private val store = object : McpConnections {
        override suspend fun enabledServers() = listOf(server)
        override suspend fun serverById(id: String) = server
        override suspend fun connectionSnapshot(id: String): McpConnectionSnapshot {
            unavailable?.let { throw it }
            return current
        }
        override suspend fun oauthConnectionSnapshot(id: String, grant: String) = current
        override suspend fun oauthServerIfGrantCurrent(id: String, grant: String) = current.server
        override suspend fun saveDiscovery(connection: McpConnectionSnapshot, discovered: McpServerSetting) =
            error("unexpected save")
        override suspend fun recordDiscoveryFailure(connection: McpConnectionSnapshot, message: String) =
            error("unexpected failure")
    }
    private val operations = McpServerOperations(store, McpClientFactory { error("unexpected context") })

    @Test fun previewRejectsAChangedCredentialBeforeOpeningTheClient() = runBlocking {
        current = McpConnectionSnapshot(server, null, "new")
        val failure = runCatching {
            operations.previewCatalog(server, { "old" }) { error("unexpected preview") }
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals("MCP 凭据已变化，请刷新目录", failure?.message)
    }

    @Test fun replacementWhileResolvingCredentialsIsExcludedFromDiscoveryAndProbe() = runBlocking {
        current = McpConnectionSnapshot(server.copy(createdAt = server.createdAt + 1), null, null)
        assertTrue(McpRunDirectory.load(store, operations).tools.isEmpty())
        val failure = runCatching { operations.callTool(server.id, "lookup", JSONObject()) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals("MCP 连接已变化，请刷新目录", failure?.message)
    }

    @Test fun availabilityPreservesCancellationAndRejectsUnexpectedIdentityOrGrant() = runBlocking {
        assertTrue(operations.isAvailable(tool))
        current = McpConnectionSnapshot(server.copy(id = "another"), null, null)
        assertFalse(operations.isAvailable(tool))
        current = McpConnectionSnapshot(server, null, null, oauthGrantRevision = "other")
        assertNull(operations.refreshGrant(tool, "original"))
        unavailable = IllegalStateException("not available")
        assertFalse(operations.isAvailable(tool))
        unavailable = CancellationException("stop")
        val failure = runCatching { operations.isAvailable(tool) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
    }

    @Test fun resourceReaderAndSameNamedRemoteToolRemainDistinct() = runBlocking {
        val remote = definition.copy(name = "nexo_read_resource")
        current = McpConnectionSnapshot(
            server.copy(tools = listOf(remote), enabledToolNames = setOf(remote.name)), null, null,
        )
        val snapshot = McpRunDirectory.load(store, operations)
        val name = McpRunDirectory.modelToolName(server.id, remote.name)
        assertEquals(2, snapshot.tools.size)
        assertFalse(requireNotNull(snapshot.resolve(name)).resourceReader)
        assertNotEquals(name, snapshot.tools.single { it.resourceReader }.modelName)
        assertTrue(McpRunDirectory(listOf(tool, tool)).tools.isEmpty())
    }

    @Test fun textByteCapCannotSplitNonBmpCharacter() {
        val prefix = "x".repeat(64 * 1024 - 1)
        val response = JSONObject().put("resultType", "complete").put("content", JSONArray().put(
            JSONObject().put("type", "text").put("text", prefix + "\uD840\uDC00"),
        ))
        val result = McpResultAdapter(McpRunDirectory(listOf(tool))).adaptResult(tool, response, McpProtocolMode.LATEST)
        val json = JSONObject(result.content)
        assertTrue(result.sensitive)
        assertTrue(json.getBoolean("truncated"))
        assertEquals(prefix, json.getJSONArray("content").getString(0))
    }
}
