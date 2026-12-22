package io.github.mangi.nexo.ui.screens.mcp

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpToolDefinition
import io.github.mangi.nexo.data.model.McpTransportType
import io.github.mangi.nexo.data.repository.McpCredentialStatus
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.components.StatusWarning
import top.yukonga.miuix.kmp.basic.Icon
import io.github.zhh_lgtm.nexo.ui.foundation.NexoPageLoadingIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun mcpExecutionLabel(target: String, backend: String): String =
    if (target == "android") "Android" else "Ubuntu 24.04 · ${if (backend == "proot") "PRoot" else "Root"}"

internal fun mcpShouldShowBrowserAuthorization(
    server: McpServerSetting,
    officialCredentialPage: String?,
): Boolean = server.transportType == McpTransportType.HTTP &&
    server.url.startsWith("https://", ignoreCase = true) &&
    server.launchCommand.isBlank() &&
    (officialCredentialPage != null || !McpAuthorizationType.isProtected(server.authorizationType))

internal fun mcpOAuthNeedsReauthorization(
    authorizationType: String,
    credentialStatus: McpCredentialStatus?,
): Boolean = authorizationType == McpAuthorizationType.OAUTH &&
    credentialStatus in setOf(McpCredentialStatus.MISSING, McpCredentialStatus.UNAVAILABLE)

internal fun mcpOAuthActionTitle(
    officialCredentialPage: String?,
    authorizationType: String,
    credentialStatus: McpCredentialStatus?,
): String = when {
    officialCredentialPage != null -> "腾讯会议授权"
    mcpOAuthNeedsReauthorization(authorizationType, credentialStatus) -> "重新浏览器授权"
    authorizationType == McpAuthorizationType.OAUTH -> "浏览器授权 / 重新授权"
    else -> "浏览器授权"
}

internal fun mcpOAuthActionSummary(
    officialCredentialPage: String?,
    authorizationType: String,
    credentialStatus: McpCredentialStatus?,
): String? = when (credentialStatus) {
    McpCredentialStatus.AVAILABLE -> when {
        officialCredentialPage != null -> "凭据已保存 · 可重新授权"
        authorizationType == McpAuthorizationType.OAUTH -> "已授权 · 可重新授权"
        else -> null
    }
    McpCredentialStatus.MISSING -> when {
        authorizationType == McpAuthorizationType.OAUTH -> "授权已失效，请重新授权"
        officialCredentialPage != null -> "未配置凭据或已失效，请重新授权"
        else -> "未授权 · 点按前往浏览器授权"
    }
    McpCredentialStatus.UNAVAILABLE -> "授权已失效或不可用，请重新授权"
    null -> null
}

@Composable
internal fun McpOAuthReauthWarningBanner(
    onReauthorize: () -> Unit,
    enabled: Boolean,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = NexoIcons.WarningAmber,
            contentDescription = null,
            tint = StatusError,
            modifier = Modifier.size(20.dp),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = "授权已失效，请重新授权",
                style = MiuixTheme.textStyles.body2,
                fontWeight = FontWeight.SemiBold,
                color = StatusError,
            )
            Text(
                text = "当前 OAuth 令牌已缺失或过期，重新完成浏览器授权后即可恢复工具调用。",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        NexoCompactAction(
            text = "重新授权",
            enabled = enabled,
            selected = true,
            onClick = onReauthorize,
        )
    }
}

@Composable
internal fun McpWarmStdioSessionRow(
    server: McpServerSetting,
    localProcessRunning: Boolean,
    working: Boolean,
    onRestartSession: () -> Unit,
) {
    val isStdio = server.transportType == McpTransportType.STDIO
    val pillText = when {
        !server.enabled -> "已停用"
        !isStdio && localProcessRunning -> "托管运行中"
        !isStdio -> "未启动"
        server.lastError != null -> "会话异常"
        server.lastHealthyAt != null -> "温会话就绪"
        else -> "待预热"
    }
    val pillTone = when {
        !server.enabled -> NexoStatusTone.Neutral
        server.lastError != null -> NexoStatusTone.Danger
        (isStdio && server.lastHealthyAt != null) || localProcessRunning -> NexoStatusTone.Positive
        else -> NexoStatusTone.Warning
    }
    val summary = when {
        !server.enabled -> "启用服务后将在对话任务内复用温会话进程。"
        isStdio -> "常驻温会话（${mcpExecutionLabel(server.executionTarget, server.linuxBackend)}）：单次任务内复用 STDIO 子进程，异常退出自动重建。"
        localProcessRunning -> "本地托管 HTTP 进程运行中（${mcpExecutionLabel(server.executionTarget, server.linuxBackend)}）。"
        else -> "本地托管服务未启动，调用工具或重启会话时将自动拉起。"
    }
    val iconTint = when (pillTone) {
        NexoStatusTone.Positive -> StatusSuccess
        NexoStatusTone.Danger -> StatusError
        NexoStatusTone.Warning -> StatusWarning
        NexoStatusTone.Neutral -> MiuixTheme.colorScheme.onSurfaceVariantSummary
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = NexoIcons.Bolt,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = if (isStdio) "STDIO 常驻温会话" else "本地托管进程会话",
                style = MiuixTheme.textStyles.body2,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
            NexoStatusPill(text = pillText, tone = pillTone)
        }
        Text(
            text = summary,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            NexoCompactAction(
                text = if (isStdio) "重启并刷新会话" else "重启本地服务",
                icon = NexoIcons.RestartAlt,
                enabled = !working && server.enabled,
                onClick = onRestartSession,
            )
        }
    }
}

@Composable
internal fun McpExecutionBindingPicker(
    target: String,
    backend: String,
    enabled: Boolean,
    onTarget: (String) -> Unit,
    onBackend: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("运行位置", style = MiuixTheme.textStyles.body2)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("android" to "Android", "debian" to "Ubuntu 24.04").forEach { (value, label) ->
                val selected = target == value
                NexoCompactAction(
                    text = label,
                    selected = selected,
                    icon = if (selected) NexoIcons.Check else null,
                    enabled = enabled,
                    onClick = { onTarget(value) },
                )
            }
        }
        if (target != "android") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("chroot" to "Root", "proot" to "PRoot").forEach { (value, label) ->
                    val selected = backend == value
                    NexoCompactAction(
                        text = label,
                        selected = selected,
                        icon = if (selected) NexoIcons.Check else null,
                        enabled = enabled,
                        onClick = { onBackend(value) },
                    )
                }
            }
            Text(
                "使用 Ubuntu 24.04 Linux 共享底座，工作目录填写实例内绝对路径。未安装或不可运行时会报错。",
                style = MiuixTheme.textStyles.footnote2,
            )
        }
    }
}

@Composable
internal fun McpToolDebugDialog(
    tool: McpToolDefinition,
    serverEnabled: Boolean,
    debugArgs: String,
    debugWorking: Boolean,
    debugResult: String?,
    debugFailed: Boolean,
    onArgsChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    WindowDialog(
        show = true,
        title = stringResource(R.string.mcp_debug_tool),
        summary = tool.name,
        onDismissRequest = { if (!debugWorking) onDismiss() },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NexoIconTile(NexoIcons.Science, tone = NexoIconTone.TOOL)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("调用参数", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium)
                    Text("JSON", style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
                if (debugWorking) NexoPageLoadingIndicator(size = 18.dp)
            }
            TextField(
                value = debugArgs,
                onValueChange = onArgsChange,
                label = stringResource(R.string.mcp_debug_arguments),
                enabled = !debugWorking,
                modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
            )
            debugResult?.let { result ->
                Card(Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(13.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            Icon(
                                if (debugFailed) NexoIcons.ErrorOutline else NexoIcons.CheckCircle,
                                contentDescription = null,
                                modifier = Modifier.size(17.dp),
                                tint = if (debugFailed) MiuixTheme.colorScheme.error else NexoIconTone.SYSTEM.accent,
                            )
                            Text(
                                if (debugFailed) "调用失败" else "调用结果",
                                style = MiuixTheme.textStyles.footnote1,
                                fontWeight = FontWeight.Medium,
                                color = if (debugFailed) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurface,
                            )
                        }
                        Text(
                            result,
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
            MiuixDialogActions(
                confirmText = stringResource(if (debugWorking) R.string.mcp_debug_running else R.string.mcp_debug_call),
                confirmEnabled = serverEnabled && !debugWorking,
                onCancel = { if (!debugWorking) onDismiss() },
                onConfirm = onConfirm,
            )
        }
    }
}
