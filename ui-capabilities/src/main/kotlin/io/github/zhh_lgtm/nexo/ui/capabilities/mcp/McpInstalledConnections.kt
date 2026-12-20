package io.github.zhh_lgtm.nexo.ui.capabilities.mcp

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

data class McpInstalledConnection(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val lastError: String?,
    val wasHealthy: Boolean,
    val toolsExpired: Boolean,
    val activeToolCount: Int,
    val toolCount: Int,
    val endpointLabel: String,
    val stdioExecutionLabel: String?,
)

sealed interface McpInstalledConnectionsState {
    data object Loading : McpInstalledConnectionsState
    data object Failed : McpInstalledConnectionsState
    data class Loaded(val connections: List<McpInstalledConnection>) : McpInstalledConnectionsState
}

enum class McpConnectionTone { Neutral, Positive, Warning, Danger }

enum class McpWorkshopCredentialProblem { Missing, Unavailable }

interface McpConnectionChrome {
    @Composable fun Card(modifier: Modifier, edgeToEdge: Boolean = false, content: @Composable ColumnScope.() -> Unit)
    @Composable fun HubTile(risk: Boolean = false, overview: Boolean = false)
    @Composable fun StatusPill(text: String, tone: McpConnectionTone)
    @Composable fun TagChip(text: String, emphasized: Boolean = false)
    @Composable fun WorkshopClickableRow(
        modifier: Modifier,
        padding: PaddingValues,
        enabled: Boolean,
        onClick: () -> Unit,
        content: @Composable RowScope.() -> Unit,
    )
}

fun LazyListScope.mcpInstalledConnections(
    state: McpInstalledConnectionsState,
    chrome: McpConnectionChrome,
    loading: @Composable () -> Unit,
    heading: @Composable (Int) -> Unit,
    empty: @Composable () -> Unit,
    onOpenConnection: (String) -> Unit,
    workshopRow: (@Composable (McpInstalledConnection, () -> Unit) -> Unit)? = null,
) {
    if (workshopRow == null) item(key = "mcp_overview") {
        if (state is McpInstalledConnectionsState.Loaded) McpConnectionOverviewCard(state.connections, chrome)
    }
    when (state) {
        McpInstalledConnectionsState.Loading -> item(key = "servers_loading") { loading() }
        McpInstalledConnectionsState.Failed -> Unit
        is McpInstalledConnectionsState.Loaded -> {
            val connections = state.connections
            item(key = "servers_heading") { heading(connections.size) }
            if (connections.isEmpty()) {
                item(key = "servers_empty") { empty() }
            } else {
                connections.forEach { connection ->
                    item(key = "server:${connection.id}") {
                        val onClick = { onOpenConnection(connection.id) }
                        if (workshopRow != null) workshopRow(connection, onClick)
                        else McpServerListCard(connection, chrome, onClick)
                    }
                }
            }
        }
    }
}

@Composable
private fun McpConnectionOverviewCard(connections: List<McpInstalledConnection>, chrome: McpConnectionChrome) {
    val spacing = LocalNexoThemeTokens.current.spacing
    val healthy = connections.count { it.enabled && it.lastError.isNullOrBlank() && it.wasHealthy && !it.toolsExpired }
    val tools = connections.sumOf { it.activeToolCount }
    chrome.Card(Modifier.fillMaxWidth().padding(horizontal = spacing.pageHorizontal, vertical = 8.dp)) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            chrome.HubTile(overview = true)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("MCP 连接", style = MiuixTheme.textStyles.title3, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    chrome.TagChip("${connections.size} 个连接")
                    chrome.TagChip("$tools 项工具", emphasized = true)
                    if (connections.isNotEmpty()) chrome.TagChip("$healthy 个正常")
                }
            }
            chrome.StatusPill(
                text = if (connections.isEmpty()) "未配置" else if (healthy > 0) "曾连接成功" else "待连接",
                tone = if (healthy > 0) McpConnectionTone.Positive else McpConnectionTone.Neutral,
            )
        }
    }
}

@Composable
private fun McpServerListCard(server: McpInstalledConnection, chrome: McpConnectionChrome, onClick: () -> Unit) {
    val failed = !server.lastError.isNullOrBlank()
    val status = when {
        !server.enabled -> "已停用" to McpConnectionTone.Neutral
        failed -> "需处理" to McpConnectionTone.Danger
        server.toolsExpired -> "目录待刷新" to McpConnectionTone.Warning
        server.wasHealthy -> "最近检测成功" to McpConnectionTone.Positive
        else -> "待检测" to McpConnectionTone.Warning
    }
    val spacing = LocalNexoThemeTokens.current.spacing
    chrome.Card(Modifier.fillMaxWidth().padding(horizontal = spacing.pageHorizontal, vertical = 4.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = spacing.rowHorizontal, vertical = spacing.rowVertical),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            chrome.HubTile(risk = failed)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = server.name,
                        modifier = Modifier.weight(1f),
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    chrome.StatusPill(text = status.first, tone = status.second)
                }
                Text(
                    text = when {
                        !server.enabled -> "启用连接后可使用已开放的工具"
                        failed -> server.lastError.orEmpty().take(90)
                        !server.wasHealthy -> "打开连接详情并刷新工具列表"
                        server.activeToolCount == 0 -> "打开连接详情并启用需要的工具"
                        else -> server.endpointLabel
                    },
                    style = MiuixTheme.textStyles.footnote1,
                    color = if (failed) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    chrome.TagChip(server.stdioExecutionLabel?.let { "STDIO · $it" } ?: "HTTP")
                    chrome.TagChip("${server.activeToolCount}/${server.toolCount} 工具", emphasized = true)
                }
            }
            Icon(
                imageVector = NexoIcons.ChevronRight,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
            )
        }
    }
}

@Composable
fun McpWorkshopInstalledRow(
    server: McpInstalledConnection,
    credentialProblem: McpWorkshopCredentialProblem?,
    chrome: McpConnectionChrome,
    leading: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    val status = when {
        !server.enabled -> "未启用" to McpConnectionTone.Neutral
        credentialProblem == McpWorkshopCredentialProblem.Missing -> "待授权" to McpConnectionTone.Warning
        credentialProblem == McpWorkshopCredentialProblem.Unavailable -> "凭据不可用" to McpConnectionTone.Danger
        !server.lastError.isNullOrBlank() -> "需处理" to McpConnectionTone.Danger
        server.toolsExpired -> "目录待刷新" to McpConnectionTone.Warning
        server.wasHealthy && server.toolCount == 0 -> "无工具" to McpConnectionTone.Neutral
        server.wasHealthy && server.activeToolCount == 0 -> "未启用工具" to McpConnectionTone.Neutral
        server.wasHealthy -> "上次检测正常" to McpConnectionTone.Positive
        else -> "待检测" to McpConnectionTone.Warning
    }
    val transport = if (server.stdioExecutionLabel != null) "STDIO" else "HTTP"
    McpWorkshopRow(
        title = server.name,
        summary = "$transport · 已启用 ${server.activeToolCount} / ${server.toolCount} 个工具",
        status = status,
        trailingStatus = true,
        chrome = chrome,
        leading = leading,
        onClick = onClick,
    )
}

@Composable
fun McpWorkshopRow(
    title: String,
    summary: String,
    status: Pair<String, McpConnectionTone>,
    chrome: McpConnectionChrome,
    leading: @Composable () -> Unit,
    installed: Boolean = false,
    enabled: Boolean = true,
    working: Boolean = false,
    trailingStatus: Boolean = false,
    onClick: () -> Unit,
) {
    val spacing = LocalNexoThemeTokens.current.spacing
    chrome.Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.pageHorizontal, vertical = 4.dp),
        edgeToEdge = true,
    ) {
        chrome.WorkshopClickableRow(
            modifier = Modifier.fillMaxWidth(),
            padding = PaddingValues(horizontal = 14.dp, vertical = 11.dp),
            enabled = enabled,
            onClick = onClick,
        ) {
            leading()
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(summary, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (installed) chrome.StatusPill(text = "已添加", tone = McpConnectionTone.Neutral)
                    if (!trailingStatus) chrome.StatusPill(text = status.first, tone = status.second)
                }
            }
            if (trailingStatus) chrome.StatusPill(text = status.first, tone = status.second)
            if (working) InfiniteProgressIndicator(size = 18.dp)
            else Icon(NexoIcons.MirroredKeyboardArrowRight, contentDescription = null, modifier = Modifier.size(19.dp),
                tint = MiuixTheme.colorScheme.onSurfaceVariantActions)
        }
    }
}
