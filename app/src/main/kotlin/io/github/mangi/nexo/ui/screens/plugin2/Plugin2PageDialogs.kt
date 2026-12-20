package io.github.mangi.nexo.ui.screens.plugin2

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Icon
import io.github.mangi.nexo.agent.plugin2.BlockedExternalResourceNotice
import io.github.mangi.nexo.agent.plugin2.MiniAppPermissionState
import io.github.mangi.nexo.agent.plugin2.MiniAppPermissions
import io.github.mangi.nexo.agent.plugin2.MiniAppStorageSummary
import io.github.mangi.nexo.agent.plugin2.MiniAppToolApprovalRequest
import io.github.mangi.nexo.agent.plugin2.Plugin2LogEntry
import io.github.mangi.nexo.agent.plugin2.Plugin2Record
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Plugin2PageMenuDialog(
    record: Plugin2Record,
    originHost: String,
    storageSummary: MiniAppStorageSummary,
    permStates: List<MiniAppPermissionState>,
    hasPreferencesAction: Boolean,
    onTogglePermission: (capability: String, granted: Boolean) -> Unit,
    onReload: () -> Unit,
    onExport: () -> Unit,
    onShowLogs: () -> Unit,
    onOpenPreferences: () -> Unit,
    onCloseApp: () -> Unit,
    onDismiss: () -> Unit,
) {
    val tierText = if (record.trustTier.isThirdParty) "第三方隔离围栏" else "自建可信"
    WindowDialog(
        show = true,
        title = "${record.manifest.name.resolve()} · 应用控制台",
        summary = "v${record.version} · $tierText · 独立域 $originHost · SQLite ${String.format(Locale.US, "%.1f", storageSummary.dbBytes / 1024.0)} KB",
        onDismissRequest = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (permStates.isNotEmpty()) {
                Text(
                    "独立权限控制（即时生效）",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                permStates.forEach { st ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 10.dp)) {
                            Text(st.label, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text(
                                st.description,
                                fontSize = 11.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        Switch(
                            checked = st.granted,
                            onCheckedChange = { next -> onTogglePermission(st.capability, next) },
                        )
                    }
                }
                HorizontalDivider()
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NexoCompactAction("刷新页面", onClick = onReload)
                NexoCompactAction("导出 .nexusapp", onClick = onExport)
                NexoCompactAction("运行日志", onClick = onShowLogs)
                if (hasPreferencesAction) {
                    NexoCompactAction("偏好设置", onClick = onOpenPreferences)
                }
            }
            Spacer(Modifier.height(2.dp))
            MiuixDialogActions(
                confirmText = "关闭应用",
                onCancel = onDismiss,
                onConfirm = onCloseApp,
            )
        }
    }
}

@Composable
internal fun Plugin2PageToolApprovalDialog(
    request: MiniAppToolApprovalRequest,
    onReject: () -> Unit,
    onApprove: () -> Unit,
) {
    WindowDialog(
        show = true,
        title = "跨插件工具调用",
        summary = "请求插件：${request.requesterId}\n目标插件：${request.providerId}\n工具：${request.toolName}",
        onDismissRequest = onReject,
    ) {
        MiuixDialogActions(
            confirmText = "仅允许本次",
            cancelText = "拒绝",
            onCancel = onReject,
            onConfirm = onApprove,
        )
    }
}

@Composable
internal fun Plugin2PageMediaConsentDialog(
    appName: String,
    capabilities: Collection<String>,
    onReject: () -> Unit,
    onApprove: () -> Unit,
) {
    val labels = capabilities.joinToString("、") { MiniAppPermissions.labelFor(it) }
    val title = if (capabilities.size == 1 && MiniAppPermissions.LOCATION in capabilities) {
        "定位权限请求"
    } else {
        "媒体与设备权限请求"
    }
    WindowDialog(
        show = true,
        title = title,
        summary = "「$appName」正在请求${labels}，是否允许？可在右上角「应用菜单」随时收回。",
        onDismissRequest = onReject,
    ) {
        MiuixDialogActions(
            confirmText = "允许使用",
            cancelText = "拒绝",
            onCancel = onReject,
            onConfirm = onApprove,
        )
    }
}

@Composable
internal fun Plugin2PageLogsDialog(
    appName: String,
    logs: List<Plugin2LogEntry>,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    WindowDialog(
        show = true,
        title = "$appName · 运行日志",
        summary = if (logs.isEmpty()) "暂无日志或报错记录" else logs.takeLast(20).joinToString("\n") {
            "[${fmt.format(Date(it.timestamp))}] ${it.level}: ${it.message}"
        },
        onDismissRequest = onDismiss,
    ) {
        MiuixDialogActions(
            confirmText = "清空日志",
            onCancel = onDismiss,
            onConfirm = onClear,
        )
    }
}

@Composable
internal fun Plugin2ImmersiveCapsulePill(
    immersiveBgColor: Color,
    onShowMenu: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val themeTokens = LocalNexoThemeTokens.current
    val colorScheme = MiuixTheme.colorScheme
    val isDarkBg = immersiveBgColor.luminance() < 0.45f
    val hostMatchesBg = themeTokens.isDark == isDarkBg
    val pillAlpha = if (themeTokens.isGlass) 0.78f else 0.90f
    val pillSurface = when {
        hostMatchesBg -> colorScheme.surfaceContainerHigh.copy(alpha = pillAlpha)
        isDarkBg -> Color(0xCC181B22)
        else -> colorScheme.surface.copy(alpha = 0.92f)
    }
    val pillIconTint = when {
        hostMatchesBg -> colorScheme.onSurface
        isDarkBg -> Color(0xFFF3F6FC)
        else -> Color(0xFF111827)
    }
    val pillBorder = when {
        hostMatchesBg -> colorScheme.outline.copy(alpha = if (themeTokens.isDark) 0.28f else 0.18f)
        isDarkBg -> Color.White.copy(alpha = 0.18f)
        else -> Color.Black.copy(alpha = 0.10f)
    }

    Row(
        modifier = modifier
            .padding(top = 8.dp, end = 12.dp)
            .shadow(3.dp, RoundedCornerShape(999.dp))
            .clip(RoundedCornerShape(999.dp))
            .background(pillSurface)
            .border(0.6.dp, pillBorder, RoundedCornerShape(999.dp))
            .height(34.dp)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .clickable(onClick = onShowMenu)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(NexoIcons.MoreHoriz, contentDescription = "应用菜单", tint = pillIconTint, modifier = Modifier.size(18.dp))
        }
        Box(Modifier.width(0.6.dp).height(14.dp).background(pillBorder))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .clickable(onClick = onClose)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(NexoIcons.Close, contentDescription = "关闭应用", tint = pillIconTint, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
internal fun Plugin2BlockedDomainPill(
    notice: BlockedExternalResourceNotice,
    onOpenPermissions: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MiuixTheme.colorScheme
    val isPermDenied = notice.reasonCode == "PLUGIN2_PERMISSION_NOT_GRANTED"
    val suffix = if (notice.count > 1) " 等 ${notice.count} 项" else ""
    val message = if (isPermDenied) {
        "已拦截 ${notice.host}$suffix（未开启网络权限）"
    } else {
        "已拦截未声明域名 ${notice.host}$suffix"
    }
    Row(
        modifier = modifier
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .shadow(4.dp, RoundedCornerShape(999.dp))
            .clip(RoundedCornerShape(999.dp))
            .background(colorScheme.surfaceContainerHighest.copy(alpha = 0.94f))
            .border(0.6.dp, colorScheme.outline.copy(alpha = 0.24f), RoundedCornerShape(999.dp))
            .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        NexoSingleLineText(
            text = message,
            color = colorScheme.onSurface,
            fontSize = 11.sp,
            modifier = Modifier.weight(1f, fill = false),
        )
        Text(
            text = if (isPermDenied) "去授权" else "详情",
            color = colorScheme.primary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .clickable(onClick = onOpenPermissions)
                .padding(horizontal = 6.dp, vertical = 2.dp),
        )
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .clickable(onClick = onDismiss)
                .padding(4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(NexoIcons.Close, contentDescription = "关闭提示", tint = colorScheme.onSurfaceVariantSummary, modifier = Modifier.size(14.dp))
        }
    }
}
