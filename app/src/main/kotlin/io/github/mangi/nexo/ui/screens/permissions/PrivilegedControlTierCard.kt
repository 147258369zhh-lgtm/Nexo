package io.github.mangi.nexo.ui.screens.permissions

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedServerClient
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSectionTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.model.PermissionHealthItemUi
import io.github.mangi.nexo.ui.model.PermissionStatusUi
import io.github.mangi.nexo.ui.model.PrivilegedControlUi
import io.github.mangi.nexo.ui.model.RootAccessibilityRecoveryUi
import io.github.mangi.nexo.ui.model.WirelessAdbUi
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedServerState
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun privilegedActiveTierLabel(control: PrivilegedControlUi): String = when {
    control.serverState == PrivilegedServerState.DEGRADED_SHELL_FALLBACK -> "降级 Shell"
    control.activeTier == PrivilegedTier.TIER_1_ROOT -> "Tier 1 Root 特权服务"
    control.activeTier == PrivilegedTier.TIER_2_WIRELESS_ADB -> "Tier 2 无线 ADB"
    else -> "Tier 3 无障碍"
}

internal fun privilegedServerStateLabel(state: PrivilegedServerState): String = when (state) {
    PrivilegedServerState.CONNECTED -> "已连接"
    PrivilegedServerState.STARTING -> "启动中…"
    PrivilegedServerState.STOPPED -> "按需待命"
    PrivilegedServerState.DEGRADED_SHELL_FALLBACK -> "已降级至 Shell 兜底"
    PrivilegedServerState.REVOKED -> "已撤销"
    PrivilegedServerState.FAILED -> "启动失败"
}

internal fun privilegedServerStateTone(control: PrivilegedControlUi): NexoStatusTone = when {
    control.serverState == PrivilegedServerState.CONNECTED -> NexoStatusTone.Positive
    control.serverState == PrivilegedServerState.DEGRADED_SHELL_FALLBACK -> NexoStatusTone.Warning
    control.serverState == PrivilegedServerState.REVOKED ||
        control.serverState == PrivilegedServerState.FAILED -> NexoStatusTone.Danger
    control.activeTier.isPrivilegedDaemonCapable -> NexoStatusTone.Positive
    control.accessibilityAvailable -> NexoStatusTone.Neutral
    else -> NexoStatusTone.Warning
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PrivilegedControlTierCard(
    control: PrivilegedControlUi,
    wirelessAdb: WirelessAdbUi = WirelessAdbUi(),
    accessibilityItem: PermissionHealthItemUi? = null,
    rootAccessibilityRecovery: RootAccessibilityRecoveryUi? = null,
    onOpenRoot: () -> Unit = {},
    onOpenAccessibility: () -> Unit = {},
    onOpenWirelessAdbPair: () -> Unit = {},
    onSetWirelessAdbEnabled: (Boolean) -> Unit = {},
    onCheckWirelessAdb: () -> Unit = {},
    onForgetWirelessAdb: () -> Unit = {},
    onSetRootAccessibilityRecovery: (Boolean) -> Unit = {},
    onRetryRootAccessibilityRecovery: () -> Unit = {},
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val colors = MiuixTheme.colorScheme
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var wirelessExpanded by rememberSaveable { mutableStateOf(false) }

    val activeLabel = privilegedActiveTierLabel(control)
    val stateLabel = privilegedServerStateLabel(control.serverState)
    val stateTone = privilegedServerStateTone(control)
    val canReconnect = !busy &&
        ((control.rootGranted && !control.rootRevoked) ||
            (control.wirelessAdbReady && !control.wirelessAdbRevoked))

    fun reconnect() {
        if (!canReconnect) return
        busy = true
        feedback = null
        scope.launch {
            val health = withContext(Dispatchers.IO) {
                val client = NexoPrivilegedServerClient.default()
                val target = client.activeTier(context)
                if (target.isPrivilegedDaemonCapable && !client.isTierRevoked(target)) {
                    client.onTierGranted(target)
                }
                client.ensureConnected(context)
            }
            busy = false
            feedback = when (health.state) {
                PrivilegedServerState.CONNECTED -> "特权通道已连接"
                PrivilegedServerState.DEGRADED_SHELL_FALLBACK -> "已降级至 Shell 兜底"
                PrivilegedServerState.REVOKED -> "通道已撤销，请先重新授权"
                else -> health.lastError.takeIf(String::isNotBlank) ?: "连接未就绪"
            }
        }
    }

    fun setTierRevoked(tier: PrivilegedTier, revoke: Boolean) {
        if (busy) return
        busy = true
        feedback = null
        scope.launch {
            withContext(Dispatchers.IO) {
                val client = NexoPrivilegedServerClient.default()
                if (revoke) {
                    client.revokeTier(tier, reason = "user_revoked_${tier.wireName}")
                } else {
                    client.onTierGranted(tier)
                }
            }
            busy = false
            val tierName = if (tier == PrivilegedTier.TIER_1_ROOT) "Root" else "无线 ADB"
            feedback = if (revoke) "已撤销 $tierName" else "已恢复 $tierName"
        }
    }

    NexoSettingsSectionTitle("控制通道")
    NexoSettingsGroup {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                NexoIconTile(
                    icon = NexoIcons.Smartphone,
                    tone = when (stateTone) {
                        NexoStatusTone.Danger -> NexoIconTone.RISK
                        NexoStatusTone.Warning -> NexoIconTone.MEMORY
                        else -> NexoIconTone.SYSTEM
                    },
                    size = 36.dp,
                    glyphSize = 19.dp,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = activeLabel,
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stateLabel,
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NexoStatusPill(
                        text = when (control.serverState) {
                            PrivilegedServerState.CONNECTED -> "在线"
                            PrivilegedServerState.DEGRADED_SHELL_FALLBACK -> "降级"
                            PrivilegedServerState.REVOKED -> "已撤销"
                            PrivilegedServerState.FAILED -> "异常"
                            PrivilegedServerState.STARTING -> "启动中"
                            PrivilegedServerState.STOPPED -> "待命"
                        },
                        tone = stateTone,
                    )
                    Box(
                        modifier = Modifier.width(TRAILING_ACTION_SLOT_WIDTH),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        if (canReconnect) {
                            NexoCompactAction(
                                text = if (busy) "重连中" else "重连",
                                enabled = !busy,
                                onClick = ::reconnect,
                            )
                        }
                    }
                }
            }

            val statusMessage = feedback ?: control.lastError.takeIf(String::isNotBlank)
            if (statusMessage != null) {
                Text(
                    text = statusMessage,
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (feedback != null) colors.primary else colors.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Tier 1: Root (single source of truth; replaces standalone root row)
        NexoHairlineDivider(startInset = 56.dp, endInset = 16.dp)
        PrivilegedChannelRow(
            icon = NexoIcons.AdminPanelSettings,
            tone = NexoIconTone.RISK,
            title = "Root 特权",
            subtitle = null,
            pillText = when {
                control.rootRevoked -> "已撤销"
                control.rootGranted -> "已授权"
                else -> "未授权"
            },
            pillTone = when {
                control.rootRevoked -> NexoStatusTone.Danger
                control.rootGranted -> NexoStatusTone.Positive
                else -> NexoStatusTone.Neutral
            },
            actionText = when {
                control.rootRevoked -> "恢复"
                control.rootGranted -> "撤销"
                else -> null
            },
            actionEnabled = !busy,
            onAction = { setTierRevoked(PrivilegedTier.TIER_1_ROOT, revoke = !control.rootRevoked) },
            onRowClick = onOpenRoot,
        )

        // Tier 2: Wireless ADB (single source of truth; replaces standalone wireless_adb card)
        NexoHairlineDivider(startInset = 56.dp, endInset = 16.dp)
        val adbPillText = when {
            control.wirelessAdbRevoked -> "已撤销"
            wirelessAdb.connected -> "已连接"
            wirelessAdb.paired && wirelessAdb.enabled -> "已配对"
            wirelessAdb.paired -> "已停用"
            else -> "去配对"
        }
        val adbPillTone = when {
            control.wirelessAdbRevoked -> NexoStatusTone.Danger
            wirelessAdb.connected || (wirelessAdb.paired && wirelessAdb.enabled) -> NexoStatusTone.Positive
            else -> NexoStatusTone.Neutral
        }
        PrivilegedChannelRow(
            icon = NexoIcons.Wifi,
            tone = NexoIconTone.MODEL,
            title = "无线调试 (ADB)",
            subtitle = wirelessAdb.message.takeIf { wirelessAdb.paired && it.isNotBlank() },
            pillText = adbPillText,
            pillTone = adbPillTone,
            trailingChevronExpanded = if (wirelessAdb.paired) wirelessExpanded else null,
            onRowClick = {
                if (wirelessAdb.paired) {
                    wirelessExpanded = !wirelessExpanded
                } else if (!wirelessAdb.busy) {
                    onOpenWirelessAdbPair()
                }
            },
        )
        AnimatedVisibility(visible = wirelessAdb.paired && wirelessExpanded) {
            Column(modifier = Modifier.fillMaxWidth()) {
                NexoHairlineDivider(startInset = 56.dp, endInset = 16.dp)
                SwitchPreference(
                    title = "启用无线 ADB",
                    checked = wirelessAdb.enabled,
                    enabled = wirelessAdb.paired && !wirelessAdb.busy,
                    onCheckedChange = onSetWirelessAdbEnabled,
                )
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NexoCompactAction(
                        text = "检查连接",
                        enabled = !wirelessAdb.busy,
                        onClick = onCheckWirelessAdb,
                    )
                    NexoCompactAction(
                        text = "重新配对",
                        enabled = !wirelessAdb.busy,
                        onClick = onOpenWirelessAdbPair,
                    )
                    if (control.wirelessAdbRevoked || control.wirelessAdbReady) {
                        NexoCompactAction(
                            text = if (control.wirelessAdbRevoked) "恢复授权" else "撤销授权",
                            enabled = !busy && !wirelessAdb.busy,
                            onClick = {
                                setTierRevoked(
                                    PrivilegedTier.TIER_2_WIRELESS_ADB,
                                    revoke = !control.wirelessAdbRevoked,
                                )
                            },
                        )
                    }
                    NexoCompactAction(
                        text = "忘记配对",
                        enabled = !wirelessAdb.busy,
                        onClick = {
                            wirelessExpanded = false
                            onForgetWirelessAdb()
                        },
                    )
                }
            }
        }

        // Tier 3: Accessibility (single source of truth; replaces duplicate accessibility row)
        NexoHairlineDivider(startInset = 56.dp, endInset = 16.dp)
        val a11yStatus = accessibilityItem?.status ?: if (control.accessibilityAvailable) {
            PermissionStatusUi.Available
        } else {
            PermissionStatusUi.Missing
        }
        PrivilegedChannelRow(
            icon = NexoIcons.AccessibilityNew,
            tone = NexoIconTone.SYSTEM,
            title = "无障碍服务",
            subtitle = accessibilityItem?.summary?.takeIf(String::isNotBlank),
            pillText = when (a11yStatus) {
                PermissionStatusUi.Available -> "已开启"
                PermissionStatusUi.Warning -> "已断开"
                PermissionStatusUi.Missing, PermissionStatusUi.Disabled -> "去开启"
            },
            pillTone = when (a11yStatus) {
                PermissionStatusUi.Available -> NexoStatusTone.Positive
                PermissionStatusUi.Warning, PermissionStatusUi.Missing, PermissionStatusUi.Disabled -> NexoStatusTone.Warning
            },
            onRowClick = onOpenAccessibility,
        )

        if (rootAccessibilityRecovery != null && rootAccessibilityRecovery.canToggle) {
            NexoHairlineDivider(startInset = 56.dp, endInset = 16.dp)
            SwitchPreference(
                title = stringResource(R.string.recovery_title),
                summary = rootAccessibilityRecovery.summary,
                checked = rootAccessibilityRecovery.enabled,
                enabled = rootAccessibilityRecovery.canToggle,
                onCheckedChange = onSetRootAccessibilityRecovery,
            )
            if (rootAccessibilityRecovery.canRetry) {
                ArrowPreference(
                    title = stringResource(R.string.recovery_retry),
                    onClick = onRetryRootAccessibilityRecovery,
                )
            }
        }

        val activityContext = LocalContext.current
        val batteryIgnored = remember(activityContext) {
            runCatching {
                activityContext.getSystemService(PowerManager::class.java)
                    ?.isIgnoringBatteryOptimizations(activityContext.packageName) == true
            }.getOrDefault(false)
        }
        NexoHairlineDivider(startInset = 56.dp, endInset = 16.dp)
        ArrowPreference(
            title = "后台保活与自启动白名单",
            summary = if (batteryIgnored) {
                "已忽略电池优化 · 点此检查系统自启动与后台锁定"
            } else {
                "忽略电池优化并加入自启动白名单，防止锁屏后断开无障碍"
            },
            endActions = {
                NexoStatusPill(
                    text = if (batteryIgnored) "自启动" else "去优化",
                    tone = if (batteryIgnored) NexoStatusTone.Positive else NexoStatusTone.Warning,
                )
            },
            onClick = { openBatteryAndAutostartWhitelist(activityContext, batteryIgnored) },
        )
    }
}

internal fun openBatteryAndAutostartWhitelist(context: Context, batteryAlreadyIgnored: Boolean) {
    val pkg = context.packageName
    val candidates = buildList {
        if (!batteryAlreadyIgnored) {
            add(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$pkg")
                },
            )
        }
        val brand = (Build.BRAND ?: "").lowercase()
        val manufacturer = (Build.MANUFACTURER ?: "").lowercase()
        val isColorOs = brand in setOf("oppo", "oneplus", "realme", "oplus") ||
            manufacturer in setOf("oppo", "oneplus", "realme", "oplus")
        if (isColorOs) {
            listOf(
                ComponentName("com.oplus.safecenter", "com.oplus.safecenter.startupapp.StartupAppListActivity"),
                ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
                ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
                ComponentName("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"),
            ).forEach { component ->
                add(Intent().setComponent(component))
            }
        }
        add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        add(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$pkg")
            },
        )
    }
    val pm = context.packageManager
    for (intent in candidates) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (pm.resolveActivity(intent, 0) != null) {
            if (runCatching { context.startActivity(intent) }.isSuccess) return
        }
    }
}

@Composable
private fun PrivilegedChannelRow(
    icon: ImageVector,
    tone: NexoIconTone,
    title: String,
    subtitle: String?,
    pillText: String,
    pillTone: NexoStatusTone,
    actionText: String? = null,
    actionEnabled: Boolean = true,
    onAction: (() -> Unit)? = null,
    trailingChevronExpanded: Boolean? = null,
    onRowClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onRowClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        NexoIconTile(icon = icon, tone = tone)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body1,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NexoStatusPill(text = pillText, tone = pillTone)
            Box(
                modifier = Modifier.width(TRAILING_ACTION_SLOT_WIDTH),
                contentAlignment = Alignment.CenterEnd,
            ) {
                when {
                    actionText != null && onAction != null -> {
                        NexoCompactAction(
                            text = actionText,
                            enabled = actionEnabled,
                            onClick = onAction,
                        )
                    }
                    trailingChevronExpanded != null -> {
                        Icon(
                            imageVector = if (trailingChevronExpanded) NexoIcons.ExpandLess else NexoIcons.ExpandMore,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
    }
}

private val TRAILING_ACTION_SLOT_WIDTH = 56.dp
