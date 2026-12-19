package io.github.mangi.nexo.ui.screens.mcp

import io.github.mangi.nexo.agent.mcp.McpServersLoadState
import io.github.mangi.nexo.agent.mcp.mcpExpiryTimes
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpProtocolMode
import io.github.mangi.nexo.data.model.McpToolDefinition
import io.github.mangi.nexo.data.model.McpTransportType
import io.github.zhh_lgtm.nexo.ui.capabilities.mcp.McpInstalledConnectionsState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class McpServersLoadStateTest {
    @Test
    fun directoryChangesAtEachDistinctDeadlineWithoutRepositoryUpdates() = runBlocking {
        val servers = listOf(130L, 90L, 110L, 110L, null).map { deadline ->
            server().copy(toolsExpireAt = deadline, lastProtocolVersion = McpProtocolMode.LEGACY)
        }
        var now = 100L
        val waits = mutableListOf<Long>()
        val expiredCounts = mutableListOf<Int>()
        mcpExpiryTimes(servers.mapNotNull { it.toolsExpireAt }, { now }) { remaining ->
            waits += remaining
            now += remaining
        }.collect { time -> expiredCounts += servers.count { it.toolsExpired(time) } }
        assertEquals(listOf(10L, 20L), waits)
        assertEquals(listOf(1, 3, 4), expiredCounts)
    }

    @Test
    fun cancelledWaitRechecksTimeOnReturnWithoutPolling() = runBlocking {
        var now = 100L
        val waits = mutableListOf<Long>()
        val times = mcpExpiryTimes(listOf(120L), { now }) { remaining ->
            waits += remaining
            awaitCancellation()
        }
        val observed = mutableListOf<Long>()
        val visible = launch(start = CoroutineStart.UNDISPATCHED) { times.toList(observed) }
        visible.cancelAndJoin()
        now = 180L
        times.toList(observed)
        assertEquals(listOf(20L), waits)
        assertEquals(listOf(100L, 180L), observed)
    }

    @Test
    fun adapterPreservesLoadStatesAndUsesTheExistingExpiryAndActiveToolRules() {
        val stdio = server().copy(
            transportType = McpTransportType.STDIO,
            stdioCommand = "server-command",
            executionTarget = "debian",
            linuxBackend = "proot",
            tools = listOf("unique", "duplicate", "duplicate", "inactive").map {
                McpToolDefinition(name = it, inputSchemaJson = "{}")
            },
            enabledToolNames = setOf("unique", "duplicate"),
            lastHealthyAt = 80L,
            toolsExpireAt = 100L,
        )
        val disabled = stdio.copy(id = "disabled", enabled = false)
        assertEquals(McpInstalledConnectionsState.Loading, McpServersLoadState.Loading.toInstalledConnectionsState(100L))
        assertEquals(McpInstalledConnectionsState.Failed, McpServersLoadState.Failed.toInstalledConnectionsState(100L))
        assertEquals(McpInstalledConnectionsState.Loaded(emptyList()), McpServersLoadState.Loaded(emptyList()).toInstalledConnectionsState(100L))
        val rows = (McpServersLoadState.Loaded(listOf(stdio, disabled)).toInstalledConnectionsState(100L) as McpInstalledConnectionsState.Loaded).connections
        assertEquals(listOf("server", "disabled"), rows.map { it.id })
        assertEquals(listOf(1, 0), rows.map { it.activeToolCount })
        assertEquals(listOf(4, 4), rows.map { it.toolCount })
        assertEquals(listOf(true, true), rows.map { it.toolsExpired })
        assertEquals("server-command", rows.first().endpointLabel)
        assertEquals("Ubuntu 24.04 · PRoot · 温会话", rows.first().stdioExecutionLabel)
    }

    private fun server() = McpServerSetting(
        id = "server",
        name = "MCP",
        url = "https://example.invalid/mcp",
    )
}
