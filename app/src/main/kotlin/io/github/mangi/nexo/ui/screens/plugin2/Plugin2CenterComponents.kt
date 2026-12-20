package io.github.mangi.nexo.ui.screens.plugin2

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.Analytics
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Engineering
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.agent.plugin2.MiniAppPermissionState
import io.github.mangi.nexo.agent.plugin2.MiniAppShowcaseCatalog
import io.github.mangi.nexo.agent.plugin2.MiniAppStorageSummary
import io.github.mangi.nexo.agent.plugin2.Plugin2LiveSpaceInfo
import io.github.mangi.nexo.agent.plugin2.Plugin2PageBridgePolicy
import io.github.mangi.nexo.agent.plugin2.Plugin2Record
import io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeTypes
import io.github.mangi.nexo.agent.plugin2.ResidentDaemonState
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.components.StatusRunning
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.components.StatusWarning
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import java.util.Locale
import kotlin.math.abs
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun plugin2TrustTierLabel(tier: PluginTrustTier): String = when (tier) {
    PluginTrustTier.PERSONAL_TRUSTED -> "个人可信"
    PluginTrustTier.THIRD_PARTY_IMPORTED -> "第三方导入"
}

internal fun plugin2RuntimeIsolationBadge(record: Plugin2Record): String = when (record.manifest.runtime?.type) {
    Plugin2RuntimeTypes.PYTHON -> "隔离 Ubuntu Python · /nexo-plugin-data 私有数据目录"
    Plugin2RuntimeTypes.JAVASCRIPT -> "隔离 Ubuntu Node · /nexo-plugin-data 私有数据目录"
    Plugin2RuntimeTypes.QUICKJS -> "QuickJS 沙箱"
    else -> if (record.manifest.isMiniApp) "QuickJS 沙箱 · 独立 Origin 与隔离 SQLite" else "QuickJS 沙箱"
}

internal fun liveSpaceResidentBadge(info: Plugin2LiveSpaceInfo): Pair<String, Color>? {
    if (!info.isResident) return null
    return when (info.residentStatus?.state) {
        ResidentDaemonState.RUNNING -> "常驻运行" to StatusSuccess
        ResidentDaemonState.IDLE -> "常驻待命" to StatusRunning
        ResidentDaemonState.CIRCUIT_OPEN -> "常驻熔断" to StatusError
        else -> "常驻服务" to StatusRunning
    }
}

internal fun liveSpaceMissingLinuxBadge(missing: List<String>): String? = when {
    missing.isEmpty() -> null
    missing.size == 1 -> "缺 ${missing.first()}"
    else -> "缺 ${missing.size} 环境包"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Plugin2IsolationArchCard() {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("沙盒与隔离架构", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Plugin2InfoPill(text = "QuickJS 沙箱", tint = StatusRunning)
                Plugin2InfoPill(text = "独立数据目录", tint = StatusSuccess)
                Plugin2InfoPill(text = "独立 Origin & SQLite", tint = StatusSuccess)
                Plugin2InfoPill(text = "域名白名单", tint = StatusWarning)
                Plugin2InfoPill(text = "高敏权限隔离", tint = StatusWarning)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Plugin2DetailDialog(
    fresh: Plugin2Record,
    permStates: List<MiniAppPermissionState>,
    storage: MiniAppStorageSummary,
    snapshots: List<String>,
    busy: Boolean,
    liveSpace: Plugin2LiveSpaceInfo? = null,
    onOpenLinuxEnvironment: (() -> Unit)? = null,
    onRefreshWatchers: (() -> Unit)? = null,
    onToggleEnabled: (Boolean) -> Unit,
    onReviewApproval: () -> Unit,
    onTogglePermission: (String, Boolean) -> Unit,
    onUpgradeShowcaseV2: () -> Unit,
    onRollback: (String) -> Unit,
    onExport: () -> Unit,
    onLogs: () -> Unit,
    onOpenPreferences: () -> Unit,
    onUninstall: () -> Unit,
    onLaunch: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isolatedDomain = remember(fresh.id) {
        Plugin2PageBridgePolicy.originForApp(fresh.id).removePrefix("https://")
    }
    val trustLabel = plugin2TrustTierLabel(fresh.trustTier)
    val trustColor = if (fresh.trustTier.isThirdParty) StatusWarning else StatusSuccess
    val runtimeBadge = plugin2RuntimeIsolationBadge(fresh)
    val allowedDomains = fresh.manifest.network.allowedDomains
    val hasEntryPage = fresh.manifest.primaryEntryPage() != null

    WindowDialog(
        show = true,
        title = "${fresh.manifest.name.resolve()} · v${fresh.version}",
        summary = "$isolatedDomain · ${String.format(Locale.US, "%.1f", storage.dbBytes / 1024.0)} KB · ${storage.kvCount} KV",
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Plugin2InfoPill(text = trustLabel, tint = trustColor)
                    Plugin2InfoPill(text = runtimeBadge, tint = StatusRunning)
                    liveSpace?.let { info ->
                        liveSpaceResidentBadge(info)?.let { (label, tint) ->
                            val pidSuffix = info.residentStatus?.pid?.let { " · #$it" }.orEmpty()
                            Plugin2InfoPill(text = "$label$pidSuffix", tint = tint)
                        }
                        if (info.hasWatchers) {
                            Plugin2InfoPill(text = "定时刷新 ${info.watcherCount}项", tint = StatusRunning)
                        }
                        liveSpaceMissingLinuxBadge(info.missingLinuxProfiles)?.let { label ->
                            Plugin2InfoPill(
                                text = "$label · 去安装",
                                tint = StatusWarning,
                                onClick = onOpenLinuxEnvironment,
                            )
                        }
                    }
                }
                if (liveSpace != null && liveSpace.latestWatcherSummary.isNotBlank()) {
                    Text(
                        liveSpace.latestWatcherSummary,
                        fontSize = 11.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(smoothShape(12.dp))
                        .background(MiuixTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.45f))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        "外网域名白名单",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                    Text(
                        if (allowedDomains.isEmpty()) "默认网络隔离" else allowedDomains.joinToString(" · "),
                        fontSize = 11.sp,
                        color = if (allowedDomains.isEmpty()) MiuixTheme.colorScheme.onSurfaceVariantSummary else MiuixTheme.colorScheme.primary,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("应用启用状态", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Switch(checked = fresh.enabled, onCheckedChange = onToggleEnabled)
                }
                if (!fresh.approved) {
                    NexoCompactAction(
                        text = "批准高敏能力",
                        icon = Icons.Rounded.VerifiedUser,
                        enabled = !busy,
                        onClick = onReviewApproval,
                    )
                }
                if (permStates.isNotEmpty()) {
                    NexoHairlineDivider()
                    Text("权限控制", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    permStates.forEach { st ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                                Text(st.label, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                Text(
                                    "${st.capability} · ${st.description}",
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
                }
                NexoHairlineDivider()
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (fresh.id == MiniAppShowcaseCatalog.ID_FIELD_INSPECTION && fresh.version == "1.0.0") {
                        NexoCompactAction("无损升级至 v2.0.0", onClick = onUpgradeShowcaseV2)
                    }
                    if (snapshots.isNotEmpty()) {
                        NexoCompactAction("回滚至 v${snapshots.first()}", onClick = { onRollback(snapshots.first()) })
                    }
                    if (liveSpace?.hasWatchers == true && onRefreshWatchers != null) {
                        NexoCompactAction("立即刷新", enabled = !busy, onClick = onRefreshWatchers)
                    }
                    if (liveSpace?.hasMissingLinuxProfiles == true && onOpenLinuxEnvironment != null) {
                        NexoCompactAction("安装环境包", onClick = onOpenLinuxEnvironment)
                    }
                    NexoCompactAction("导出 .nexusapp", onClick = onExport)
                    NexoCompactAction("日志", onClick = onLogs)
                    if (fresh.manifest.contributes.preferences.isNotEmpty()) {
                        NexoCompactAction("偏好设置", onClick = onOpenPreferences)
                    }
                    NexoCompactAction("卸载", onClick = onUninstall)
                }
            }
            if (hasEntryPage) {
                MiuixDialogActions(
                    confirmText = "立即打开",
                    onCancel = onDismiss,
                    onConfirm = onLaunch,
                )
            } else {
                NexoTextButton(
                    text = "完成",
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun Plugin2InfoPill(
    text: String,
    tint: Color,
    onClick: (() -> Unit)? = null,
) {
    Box(
        modifier = Modifier
            .clip(smoothShape(999.dp))
            .background(tint.copy(alpha = 0.14f))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 9.dp, vertical = 4.dp),
    ) {
        Text(
            text = text,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal enum class MiniAppStatusKind { ERROR, WARNING, RUNNING, NEUTRAL }

internal data class MiniAppStatusBadge(
    val label: String,
    val kind: MiniAppStatusKind,
)

internal fun resolveMiniAppStatusBadge(
    record: Plugin2Record,
    safeMode: Boolean,
    liveSpace: Plugin2LiveSpaceInfo? = null,
): MiniAppStatusBadge = when {
    safeMode -> MiniAppStatusBadge("安全模式挂起", MiniAppStatusKind.ERROR)
    record.trippedReason != null -> MiniAppStatusBadge("已熔断", MiniAppStatusKind.ERROR)
    !record.approved -> MiniAppStatusBadge("待授权", MiniAppStatusKind.WARNING)
    !record.enabled -> MiniAppStatusBadge("已停用", MiniAppStatusKind.NEUTRAL)
    liveSpace?.residentStatus?.state == ResidentDaemonState.CIRCUIT_OPEN ->
        MiniAppStatusBadge("常驻熔断", MiniAppStatusKind.ERROR)
    liveSpace?.residentStatus?.state == ResidentDaemonState.RUNNING ->
        MiniAppStatusBadge("运行中", MiniAppStatusKind.RUNNING)
    else -> MiniAppStatusBadge("就绪", MiniAppStatusKind.NEUTRAL)
}

internal fun resolveMiniAppSemanticIcon(record: Plugin2Record): ImageVector {
    val iconKey = record.manifest.icon.trim().lowercase(Locale.ROOT)
    when (iconKey) {
        "engineering" -> return Icons.Rounded.Engineering
        "analytics" -> return Icons.Rounded.Analytics
        "map" -> return Icons.Rounded.Map
        "camera" -> return Icons.Rounded.PhotoCamera
        "audio", "music", "mic" -> return Icons.Rounded.GraphicEq
        "calendar", "timer", "schedule" -> return Icons.Rounded.Schedule
        "finance", "wallet" -> return Icons.Rounded.AccountBalanceWallet
        "note", "doc" -> return Icons.Rounded.Description
        "code", "terminal", "dev" -> return Icons.Rounded.Terminal
        "ai", "spark", "forge" -> return Icons.Rounded.AutoAwesome
        "build", "tool" -> return Icons.Rounded.Build
        "grid" -> return Icons.Rounded.GridView
    }
    val category = record.manifest.miniApp?.category.orEmpty().lowercase(Locale.ROOT)
    val combined = "$iconKey $category ${record.id.lowercase(Locale.ROOT)}"
    return when {
        "inspect" in combined || "巡检" in combined -> Icons.Rounded.Engineering
        "chart" in combined || "data" in combined || "数析" in combined -> Icons.Rounded.Analytics
        "location" in combined || "map" in combined || "地图" in combined -> Icons.Rounded.Map
        "photo" in combined || "screenshot" in combined || "截图" in combined -> Icons.Rounded.PhotoCamera
        "语音" in combined -> Icons.Rounded.GraphicEq
        "计时" in combined -> Icons.Rounded.Schedule
        "账单" in combined -> Icons.Rounded.AccountBalanceWallet
        "笔记" in combined -> Icons.Rounded.Description
        "terminal" in combined -> Icons.Rounded.Terminal
        else -> Icons.Rounded.Apps
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MiniAppLauncherTile(
    record: Plugin2Record,
    safeMode: Boolean,
    liveSpace: Plugin2LiveSpaceInfo? = null,
    onOpenLinuxEnvironment: (() -> Unit)? = null,
    onLaunch: () -> Unit,
    onInspect: () -> Unit,
) {
    val m = record.manifest
    val accent = remember(m.miniApp?.accentColor, record.id) {
        resolvePlugin2AccentColor(m.miniApp?.accentColor, record.id)
    }
    val squircleIcon = remember(record.id, m.icon, m.miniApp?.category) {
        resolveMiniAppSemanticIcon(record)
    }
    val statusBadge = remember(record, safeMode, liveSpace) {
        resolveMiniAppStatusBadge(record, safeMode, liveSpace)
    }
    val statusColor = when (statusBadge.kind) {
        MiniAppStatusKind.ERROR -> StatusError
        MiniAppStatusKind.WARNING -> StatusWarning
        MiniAppStatusKind.RUNNING -> StatusSuccess
        MiniAppStatusKind.NEUTRAL -> MiuixTheme.colorScheme.onSurfaceVariantSummary
    }
    val tileEnabled = record.enabled && !safeMode && record.trippedReason == null

    Card(modifier = Modifier.fillMaxWidth(), onClick = onLaunch) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                NexoIconTile(
                    icon = squircleIcon,
                    accentColor = accent,
                    enabled = tileEnabled,
                    size = 44.dp,
                    glyphSize = 24.dp,
                )
                Box(
                    modifier = Modifier
                        .clip(smoothShape(999.dp))
                        .clickable(onClick = onInspect)
                        .padding(6.dp),
                ) {
                    Icon(
                        Icons.Rounded.MoreHoriz,
                        contentDescription = "应用详情",
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    m.name.resolve(),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val cat = m.miniApp?.category?.takeIf { it.isNotBlank() } ?: "独立应用"
                Text(
                    "$cat · v${record.version}",
                    fontSize = 11.sp,
                    color = accent,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                m.description.resolve().ifBlank { record.id },
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (liveSpace != null && (liveSpace.isResident || liveSpace.hasWatchers || liveSpace.hasMissingLinuxProfiles)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    liveSpaceResidentBadge(liveSpace)?.let { (label, tint) ->
                        Plugin2InfoPill(text = label, tint = tint)
                    }
                    if (liveSpace.hasWatchers) {
                        Plugin2InfoPill(text = "定时刷新", tint = StatusRunning)
                    }
                    liveSpaceMissingLinuxBadge(liveSpace.missingLinuxProfiles)?.let { label ->
                        Plugin2InfoPill(text = label, tint = StatusWarning, onClick = onOpenLinuxEnvironment)
                    }
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(smoothShape(999.dp))
                        .background(statusColor.copy(alpha = if (statusBadge.kind == MiniAppStatusKind.NEUTRAL) 0.55f else 1f)),
                )
                Text(statusBadge.label, fontSize = 11.sp, color = statusColor, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
internal fun CreateOptionTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(smoothShape(14.dp))
            .background(MiuixTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.5f))
            .border(0.6.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.25f), smoothShape(14.dp))
            .clickable(onClick = onClick)
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NexoIconTile(
            icon = icon,
            accentColor = MiuixTheme.colorScheme.primary,
            size = 38.dp,
            glyphSize = 20.dp,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, fontSize = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ToolPluginRecordCard(
    record: Plugin2Record,
    safeMode: Boolean,
    snapshots: List<String>,
    liveSpace: Plugin2LiveSpaceInfo? = null,
    onOpenLinuxEnvironment: (() -> Unit)? = null,
    onToggle: (Boolean) -> Unit,
    onInspect: () -> Unit,
    onOpenPage: (String, String) -> Unit,
    onOpenPreferences: () -> Unit,
    onReviewApproval: () -> Unit,
    onReload: () -> Unit,
    onRollback: (String?) -> Unit,
    onLogs: () -> Unit,
    onUninstall: () -> Unit,
) {
    val m = record.manifest
    val firstPage = m.contributes.configPage ?: m.contributes.uiEntries.firstNotNullOfOrNull { it.page }
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 5.dp)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = 10.dp)) {
                    Text(
                        "${m.name.resolve()} v${record.version}",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "${record.id} · ${plugin2TrustTierLabel(record.trustTier)}" + (if (safeMode) " · 安全模式挂起" else ""),
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(checked = record.enabled, onCheckedChange = onToggle)
            }
            record.trippedReason?.let { reason ->
                Text(reason, fontSize = 12.sp, color = MiuixTheme.colorScheme.error)
            }
            val desc = m.description.resolve()
            if (desc.isNotEmpty()) {
                Text(desc, fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
            if (liveSpace != null && (liveSpace.isResident || liveSpace.hasWatchers || liveSpace.hasMissingLinuxProfiles)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    liveSpaceResidentBadge(liveSpace)?.let { (label, tint) ->
                        Plugin2InfoPill(text = label, tint = tint)
                    }
                    if (liveSpace.hasWatchers) {
                        Plugin2InfoPill(text = "定时刷新", tint = StatusRunning)
                    }
                    liveSpaceMissingLinuxBadge(liveSpace.missingLinuxProfiles)?.let { label ->
                        Plugin2InfoPill(text = label, tint = StatusWarning, onClick = onOpenLinuxEnvironment)
                    }
                }
            }
            val summaryLines = m.permissionSummaryLines()
            if (summaryLines.isNotEmpty()) {
                Text(summaryLines.joinToString(" · "), fontSize = 11.sp, color = MiuixTheme.colorScheme.primary)
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!record.approved) {
                    NexoCompactAction("批准高敏能力", onClick = onReviewApproval)
                }
                NexoCompactAction("详情 / 权限", onClick = onInspect)
                if (firstPage != null) {
                    NexoCompactAction("打开界面", onClick = { onOpenPage(firstPage, m.name.resolve()) })
                }
                if (m.contributes.preferences.isNotEmpty()) {
                    NexoCompactAction("偏好设置", onClick = onOpenPreferences)
                }
                if (record.sourceKind == "dev") {
                    NexoCompactAction("热重载", onClick = onReload)
                }
                if (snapshots.isNotEmpty()) {
                    NexoCompactAction("回滚 v${snapshots.first()}", onClick = { onRollback(snapshots.first()) })
                }
                NexoCompactAction("日志", onClick = onLogs)
                NexoCompactAction("卸载", onClick = onUninstall)
            }
        }
    }
}

private fun resolvePlugin2AccentColor(hex: String?, pluginId: String): Color {
    if (!hex.isNullOrBlank()) {
        runCatching { return Color(android.graphics.Color.parseColor(hex.trim())) }
    }
    val palette = listOf(
        Color(0xFF2563EB),
        Color(0xFF0D9488),
        Color(0xFF7C3AED),
        Color(0xFFDB2777),
        Color(0xFFEA580C),
        Color(0xFF059669),
    )
    return palette[abs(pluginId.hashCode()) % palette.size]
}
