package io.github.mangi.nexo.ui.screens.mcp

import io.github.mangi.nexo.agent.mcp.McpServersLoadState
import io.github.mangi.nexo.agent.mcp.ConnectorCatalogEntry
import io.github.mangi.nexo.agent.mcp.McpPresetServerIds
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import io.github.mangi.nexo.ui.components.ListEmptyState
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoInteractiveRow
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.components.NexoUiMetrics
import io.github.mangi.nexo.ui.components.nexoRippleIndication
import io.github.mangi.nexo.ui.components.rememberNexoInteractionSource
import io.github.mangi.nexo.ui.pages.providers.TagChip as ProviderTagChip
import io.github.mangi.nexo.ui.pages.providers.TagChipTone
import io.github.zhh_lgtm.nexo.ui.capabilities.mcp.McpConnectionChrome
import io.github.zhh_lgtm.nexo.ui.capabilities.mcp.McpConnectionTone
import io.github.zhh_lgtm.nexo.ui.capabilities.mcp.McpInstalledConnection
import io.github.zhh_lgtm.nexo.ui.capabilities.mcp.McpInstalledConnectionsState
import io.github.zhh_lgtm.nexo.ui.capabilities.mcp.mcpInstalledConnections
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun McpServersLoadState.toInstalledConnectionsState(now: Long): McpInstalledConnectionsState = when (this) {
    McpServersLoadState.Loading -> McpInstalledConnectionsState.Loading
    McpServersLoadState.Failed -> McpInstalledConnectionsState.Failed
    is McpServersLoadState.Loaded -> McpInstalledConnectionsState.Loaded(servers.map { it.toInstalledConnection(now) })
}

private fun McpServerSetting.toInstalledConnection(now: Long): McpInstalledConnection {
    val stdio = transportType == McpTransportType.STDIO
    return McpInstalledConnection(
        id = id,
        name = name,
        enabled = enabled,
        lastError = lastError,
        wasHealthy = lastHealthyAt != null,
        toolsExpired = toolsExpired(now),
        activeToolCount = activeTools.size,
        toolCount = tools.size,
        endpointLabel = if (stdio) stdioCommand else url,
        stdioExecutionLabel = if (stdio) {
            val env = mcpExecutionLabel(executionTarget, linuxBackend)
            if (enabled) "$env · 温会话" else env
        } else null,
    )
}

internal fun LazyListScope.installedMcpConnectionItems(
    state: McpInstalledConnectionsState,
    workshopServers: Map<String, McpServerSetting>?,
    directoryByCatalogId: Map<String, ConnectorCatalogEntry>,
    onAdd: () -> Unit,
    onOpenServer: (String) -> Unit,
    showServerHeading: Boolean = true,
) {
    val workshopRow: (@Composable (McpInstalledConnection, () -> Unit) -> Unit)? = workshopServers?.let { servers ->
        { connection, onClick ->
            val server = servers.getValue(connection.id)
            val entry = McpPresetServerIds.catalogId(server.id)?.let(directoryByCatalogId::get)
            McpWorkshopServerRow(server, connection, entry, onClick)
        }
    }
    mcpInstalledConnections(
        state = state,
        chrome = AppMcpConnectionChrome,
        loading = {
            Text(
                text = stringResource(R.string.mcp_servers_loading),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 18.dp),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        },
        heading = { count ->
            if (showServerHeading) NexoSettingsSmallTitle(
                stringResource(R.string.mcp_configured_servers, count),
                modifier = Modifier.padding(start = 4.dp, bottom = 2.dp),
            )
        },
        empty = {
            NexoSettingsCard(Modifier.padding(horizontal = 16.dp).padding(bottom = NexoUiMetrics.groupGap)) {
                ListEmptyState(
                    title = stringResource(R.string.mcp_empty_title),
                    summary = stringResource(R.string.mcp_empty_summary),
                    icon = Icons.Rounded.Hub,
                    action = { NexoTextButton(text = stringResource(R.string.mcp_add_server), onClick = onAdd) },
                )
            }
        },
        onOpenConnection = onOpenServer,
        workshopRow = workshopRow,
    )
}

internal object AppMcpConnectionChrome : McpConnectionChrome {
    @Composable
    override fun Card(modifier: Modifier, edgeToEdge: Boolean, content: @Composable ColumnScope.() -> Unit) {
        if (edgeToEdge) NexoSettingsCard(modifier, insideMargin = PaddingValues(0.dp), content = content)
        else NexoSettingsCard(modifier, content = content)
    }

    @Composable
    override fun HubTile(risk: Boolean, overview: Boolean) {
        val tone = if (risk) NexoIconTone.RISK else NexoIconTone.TOOL
        if (overview) NexoIconTile(Icons.Rounded.Hub, tone = tone, size = 42.dp, glyphSize = 22.dp)
        else NexoIconTile(Icons.Rounded.Hub, tone = tone)
    }

    @Composable
    override fun StatusPill(text: String, tone: McpConnectionTone) {
        val appTone = when (tone) {
            McpConnectionTone.Neutral -> NexoStatusTone.Neutral
            McpConnectionTone.Positive -> NexoStatusTone.Positive
            McpConnectionTone.Warning -> NexoStatusTone.Warning
            McpConnectionTone.Danger -> NexoStatusTone.Danger
        }
        NexoStatusPill(text = text, tone = appTone)
    }

    @Composable
    override fun TagChip(text: String, emphasized: Boolean) =
        ProviderTagChip(text, if (emphasized) TagChipTone.Emphasized else TagChipTone.Normal)

    @Composable
    override fun WorkshopClickableRow(
        modifier: Modifier,
        padding: PaddingValues,
        enabled: Boolean,
        onClick: () -> Unit,
        content: @Composable RowScope.() -> Unit,
    ) {
        val interaction = rememberNexoInteractionSource()
        NexoInteractiveRow(
            interactionSource = interaction,
            enabled = enabled,
            modifier = modifier.clickable(
                interactionSource = interaction,
                indication = nexoRippleIndication(),
                enabled = enabled,
                onClick = onClick,
            ).padding(padding),
            content = content,
        )
    }
}
