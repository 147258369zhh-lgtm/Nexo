package io.github.zhh_lgtm.nexo.ui.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Clean 2-segment backend selector + single repair action row for the shared Ubuntu 24.04 base.
 * Replaces unstructured FlowRow chip clutter.
 */
@Composable
fun UbuntuSharedBasePanel(
    isChroot: Boolean,
    baseReady: Boolean,
    rootGranted: Boolean,
    selinuxRepairRecommended: Boolean,
    busy: Boolean,
    repairing: Boolean,
    normalLabel: String,
    rootLabel: String,
    onSelectNormal: () -> Unit,
    onSelectRoot: () -> Unit,
    onRepairOwnership: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    val trackShape = RoundedCornerShape(12.dp)
    val segShape = RoundedCornerShape(9.dp)

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Equal-width 2-segment backend toggle (PRoot vs Root Chroot)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(trackShape)
                .background(tokens.surface.nestedWell, trackShape)
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            BackendSegment(
                label = normalLabel,
                selected = !isChroot,
                enabled = !busy,
                shape = segShape,
                onClick = onSelectNormal,
                modifier = Modifier.weight(1f),
            )
            BackendSegment(
                label = rootLabel,
                selected = isChroot,
                enabled = !busy && rootGranted,
                shape = segShape,
                onClick = onSelectRoot,
                modifier = Modifier.weight(1f),
            )
        }

        if (selinuxRepairRecommended && baseReady) {
            val warnShape = RoundedCornerShape(10.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(warnShape)
                    .background(colors.error.copy(alpha = 0.09f), warnShape)
                    .border(tokens.border.hairlineWidth, colors.error.copy(alpha = 0.28f), warnShape)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(NexoIcons.WarningAmber, contentDescription = null, tint = colors.error, modifier = Modifier.size(16.dp))
                Text(
                    text = "权限或 SELinux 标签异常，建议修复",
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.error,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        NexoHairlineDivider()

        // Clean structured repair list row
        val rowShape = RoundedCornerShape(12.dp)
        val repairTint = if (selinuxRepairRecommended) colors.error else colors.onSurface
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(rowShape)
                .background(if (selinuxRepairRecommended) colors.error.copy(alpha = 0.08f) else tokens.surface.nestedWell, rowShape)
                .clickable(enabled = !busy && baseReady, role = Role.Button, onClick = onRepairOwnership)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = NexoIcons.BuildCircle,
                contentDescription = null,
                tint = if (!baseReady) colors.onSurfaceVariantSummary.copy(alpha = 0.45f)
                else if (selinuxRepairRecommended) colors.error else colors.primary,
                modifier = Modifier.size(18.dp),
            )
            NexoSingleLineText(
                text = if (repairing) "正在修复权限 / SELinux…" else "修复权限 / SELinux 上下文",
                style = MiuixTheme.textStyles.body2,
                fontWeight = FontWeight.Medium,
                color = if (!baseReady) colors.onSurfaceVariantSummary.copy(alpha = 0.45f) else repairTint,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = NexoIcons.ChevronRight,
                contentDescription = null,
                tint = colors.onSurfaceVariantSummary.copy(alpha = 0.65f),
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun BackendSegment(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    Box(
        modifier = modifier
            .height(36.dp)
            .clip(shape)
            .background(if (selected) tokens.surface.cardElevated else Color.Transparent, shape)
            .clickable(enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        NexoSingleLineText(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = when {
                !enabled -> colors.onSurfaceVariantSummary.copy(alpha = 0.42f)
                selected -> colors.primary
                else -> colors.onSurfaceVariantSummary
            },
        )
    }
}

data class RemoteDevPortRowUi(
    val port: Int,
    val label: String,
    val lanReachable: Boolean,
    val alive: Boolean,
)

/**
 * Clean structured Remote Dev services panel (SSH, WebDAV, Local Ports) with aligned
 * status rows and equal-width utility bars instead of scattered FlowRow chips.
 */
@Composable
fun RemoteDevServicesPanel(
    sshRunning: Boolean,
    sshPackageMissing: Boolean,
    installingSsh: Boolean,
    sshPort: Int,
    lanAddress: String,
    authorizedKeysCount: Int,
    canCopySsh: Boolean,
    canCopyVsCode: Boolean,
    webDavRunning: Boolean,
    webDavPort: Int,
    canCopyWebDav: Boolean,
    actionEnabled: Boolean,
    localBusy: Boolean,
    ports: List<RemoteDevPortRowUi>,
    portsEmptyTip: String,
    onInstallSsh: () -> Unit,
    onToggleSsh: () -> Unit,
    onOpenKeys: () -> Unit,
    onCopySsh: () -> Unit,
    onCopyVsCode: () -> Unit,
    onToggleWebDav: () -> Unit,
    onCopyWebDav: () -> Unit,
    onOpenPort: (Int) -> Unit,
    onCopyPort: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // 1. SSH Service Row + Equal-width 3-column utility row
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    NexoSingleLineText(
                        text = if (sshRunning) "SSH 终端 · 端口 $sshPort" else "SSH 终端",
                        style = MiuixTheme.textStyles.body2,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    NexoSingleLineText(
                        text = when {
                            sshPackageMissing -> "尚未安装 OpenSSH 服务"
                            lanAddress.isNotBlank() -> "$lanAddress · 公钥 $authorizedKeysCount 把"
                            else -> if (authorizedKeysCount > 0) "已配 $authorizedKeysCount 把公钥" else "请先添加 SSH 公钥"
                        },
                        style = MiuixTheme.textStyles.footnote2,
                        color = if (sshPackageMissing || authorizedKeysCount == 0) colors.error.copy(alpha = 0.85f)
                        else colors.onSurfaceVariantSummary,
                    )
                }
                ServiceActionPill(
                    label = when {
                        sshPackageMissing -> if (installingSsh) "安装中" else "安装 SSH"
                        sshRunning -> "停止"
                        else -> "启动"
                    },
                    icon = if (sshPackageMissing) NexoIcons.Download else NexoIcons.Terminal,
                    emphasized = sshPackageMissing || sshRunning,
                    enabled = actionEnabled,
                    onClick = if (sshPackageMissing) onInstallSsh else onToggleSsh,
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                UtilityTileButton(
                    label = "公钥 ($authorizedKeysCount)",
                    icon = NexoIcons.Key,
                    enabled = !localBusy,
                    onClick = onOpenKeys,
                    modifier = Modifier.weight(1f),
                )
                UtilityTileButton(
                    label = "复制 SSH",
                    icon = NexoIcons.ContentCopy,
                    enabled = canCopySsh,
                    onClick = onCopySsh,
                    modifier = Modifier.weight(1f),
                )
                UtilityTileButton(
                    label = "VS Code",
                    icon = NexoIcons.Code,
                    enabled = canCopyVsCode,
                    onClick = onCopyVsCode,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        NexoHairlineDivider()

        // 2. WebDAV Service Row
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    NexoSingleLineText(
                        text = if (webDavRunning) "WebDAV 挂载 · 端口 $webDavPort" else "WebDAV 文件挂载",
                        style = MiuixTheme.textStyles.body2,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    NexoSingleLineText(
                        text = if (webDavRunning) "运行中，可复制临时连接凭据" else "已停止",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
                ServiceActionPill(
                    label = if (webDavRunning) "停止" else "启动",
                    icon = NexoIcons.FolderShared,
                    emphasized = webDavRunning,
                    enabled = actionEnabled,
                    onClick = onToggleWebDav,
                )
            }
            if (canCopyWebDav) {
                UtilityTileButton(
                    label = "复制 WebDAV 凭据",
                    icon = NexoIcons.ContentCopy,
                    enabled = true,
                    onClick = onCopyWebDav,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        NexoHairlineDivider()

        // 3. Local Dev Ports Section
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NexoSingleLineText(
                    text = "本地开发端口",
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                )
                if (ports.isNotEmpty()) {
                    NexoSingleLineText(
                        text = "${ports.size} 个活动",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.primary,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            if (ports.isEmpty()) {
                Text(
                    text = portsEmptyTip,
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ports.forEach { portItem ->
                        val rowShape = RoundedCornerShape(12.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(rowShape)
                                .background(tokens.surface.nestedWell, rowShape)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            NexoSingleLineText(
                                text = ":${portItem.port} · ${portItem.label.ifBlank { "HTTP" }} · ${if (portItem.lanReachable) "局域网" else "本机"}",
                                style = MiuixTheme.textStyles.footnote1,
                                fontWeight = FontWeight.Medium,
                                color = if (portItem.alive) colors.onSurface else colors.onSurfaceVariantSummary,
                                modifier = Modifier.weight(1f),
                            )
                            ServiceActionPill(
                                label = "打开",
                                icon = NexoIcons.OpenInBrowser,
                                emphasized = true,
                                enabled = true,
                                onClick = { onOpenPort(portItem.port) },
                            )
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .background(tokens.surface.cardElevated)
                                    .clickable(role = Role.Button) { onCopyPort(portItem.port) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(NexoIcons.ContentCopy, contentDescription = "复制地址", tint = colors.onSurfaceVariantSummary, modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ServiceActionPill(
    label: String,
    icon: ImageVector,
    emphasized: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    val shape = RoundedCornerShape(10.dp)
    val bg = when {
        !enabled -> tokens.surface.nestedWell
        emphasized -> colors.primary.copy(alpha = 0.14f)
        else -> tokens.surface.nestedWell
    }
    val fg = when {
        !enabled -> colors.onSurfaceVariantSummary.copy(alpha = 0.42f)
        emphasized -> colors.primary
        else -> colors.onSurface
    }
    Row(
        modifier = Modifier
            .height(32.dp)
            .clip(shape)
            .background(bg, shape)
            .border(
                tokens.border.hairlineWidth,
                if (emphasized && enabled) colors.primary.copy(alpha = 0.30f) else tokens.border.hairlineColor,
                shape,
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
        NexoSingleLineText(label, style = MiuixTheme.textStyles.footnote2, fontWeight = FontWeight.SemiBold, color = fg)
    }
}

@Composable
private fun UtilityTileButton(
    label: String,
    icon: ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    val shape = RoundedCornerShape(10.dp)
    val fg = if (enabled) colors.onSurface else colors.onSurfaceVariantSummary.copy(alpha = 0.42f)
    Row(
        modifier = modifier
            .height(34.dp)
            .clip(shape)
            .background(tokens.surface.nestedWell, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
    ) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
        NexoSingleLineText(label, style = MiuixTheme.textStyles.footnote2, color = fg)
    }
}
