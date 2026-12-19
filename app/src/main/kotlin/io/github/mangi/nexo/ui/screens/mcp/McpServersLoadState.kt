package io.github.mangi.nexo.ui.screens.mcp

import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.repository.McpServerRepository
import io.github.mangi.nexo.agent.mcp.McpServersLoadState
import io.github.mangi.nexo.agent.mcp.mcpExpiryTimes
import io.github.mangi.nexo.agent.mcp.observeServers

@Composable
internal fun rememberMcpExpiryTime(servers: List<McpServerSetting>): Long {
    val deadlines = remember(servers) { servers.mapNotNull { it.toolsExpireAt } }
    val times = remember(deadlines) { mcpExpiryTimes(deadlines) }
    val now by times.collectAsStateWithLifecycle(initialValue = remember(deadlines) { System.currentTimeMillis() })
    return now
}

@Composable
internal fun rememberMcpServersLoadState(refreshKey: Int): McpServersLoadState {
    val state by produceState<McpServersLoadState>(McpServersLoadState.Loading, refreshKey) {
        McpServerRepository.observeServers { value = it }
    }
    return state
}
