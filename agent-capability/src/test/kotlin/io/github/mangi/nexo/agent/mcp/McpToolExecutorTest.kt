package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpToolDefinition
import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionStage
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class McpToolExecutorTest {
    private val server = McpServerSetting("s", "S", "https://s.invalid")
    private val definition = McpToolDefinition("search", inputSchemaJson = "{}")
    private val tool = McpRunTool("mcp_search", server, definition, null)
    private val call = AgentToolProtocol.ToolCall("c", tool.modelName, "{}")
    private var closes = 0
    private var sends = 0
    private var recipientCurrent = true
    private val client = object : McpClient {
        override val protocolVersion: String? = null
        override fun discoverTools() = error("unexpected discovery")
        override fun discoverCatalog() = error("unexpected catalog")
        override fun readResource(uri: String) = error("unexpected resource")
        override fun readResourcePreview(uri: String) = error("unexpected preview")
        override fun getPrompt(prompt: McpHttpClient.PromptSummary, arguments: Map<String, String>) =
            error("unexpected prompt")
        override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject {
            sends++
            return JSONObject()
        }
        override fun close() { closes++ }
    }
    private fun executor() = McpToolExecutor(
        snapshot = McpRunDirectory(listOf(tool)), available = { true },
        refreshGrant = { _, _ -> error("unexpected grant") },
        ensureReady = { _, _ -> error("unexpected launch") },
        awaitIfPaused = {}, recipientCurrent = { recipientCurrent },
        elicitation = { null }, recovery = { _, _ -> null }, clientFactory = { _, _, _ -> client },
    )

    @Test fun cancellationDuringRegistrationDoesNotLeakOrCloseClientTwice() {
        var stopped = false
        val scope = object : RunExecutionScope() {
            override fun registerCancel(cancel: () -> Unit): AutoCloseable {
                stopped = true
                cancel()
                return AutoCloseable {}
            }
            override fun throwIfCancelled() {
                if (stopped) throw CancellationException("cancelled")
            }
            override fun recordDeviceExecution(channel: DeviceExecutionChannel, stage: DeviceExecutionStage) = Unit
        }
        executor().use { executor ->
            val failure = runCatching { runBlocking(scope) { executor.execute(call) } }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(1, closes)
        }
        assertEquals(0, sends)
        assertEquals(1, closes)
    }

    @Test fun changedEgressRecipientReleasesClientWithoutSending() = runBlocking {
        recipientCurrent = false
        executor().use { executor ->
            val result = executor.execute(call)
            assertEquals("SENSITIVE_DATA_EGRESS_REQUIRES_APPROVAL", JSONObject(result.content).getString("code"))
            assertTrue(result.sensitive)
            assertEquals(1, closes)
        }
        assertEquals(0, sends)
        assertEquals(1, closes)
    }
}
