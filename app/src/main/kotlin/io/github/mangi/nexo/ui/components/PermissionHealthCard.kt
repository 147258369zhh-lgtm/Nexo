package io.github.mangi.nexo.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.model.PermissionHealthUiState
import io.github.mangi.nexo.ui.model.PermissionStatusUi
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedServerState
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier
import io.github.zhh_lgtm.nexo.ui.capabilities.SystemHealthPanel
import io.github.zhh_lgtm.nexo.ui.capabilities.SystemHealthRow

internal val healthCheckTitles = linkedMapOf(
    "accessibility" to "无障碍",
    "exact_alarm" to "精确闹钟",
    "all_files" to "所有文件访问",
    "overlay" to "悬浮窗",
    "background" to "电池白名单",
    "notifications" to "通知",
    "live_updates" to "Live Updates",
)

internal fun PermissionHealthUiState.channelSummary(): String {
    val control = privilegedControl
    val connected = control.serverState == PrivilegedServerState.CONNECTED
    val root = when {
        control.rootRevoked -> "已撤销"
        connected && control.serverTier == PrivilegedTier.TIER_1_ROOT && control.uid == 0 -> "激活中"
        control.rootGranted -> "已授权"
        else -> "未授权"
    }
    val adb = when {
        control.wirelessAdbRevoked -> "已撤销"
        connected && control.serverTier == PrivilegedTier.TIER_2_WIRELESS_ADB && control.uid == 2000 -> "激活中"
        control.wirelessAdbReady && wirelessAdb.connected -> "备用待命"
        control.wirelessAdbReady -> "已配对，未连接"
        wirelessAdb.paired -> "已关闭"
        else -> "未配对"
    }
    val accessibility = if (control.accessibilityAvailable) "可用" else "不可用"
    return "Root (uid=0) $root\nWireless ADB (uid=2000) $adb\n无障碍 $accessibility"
}

@Composable
internal fun PermissionHealthCard(state: PermissionHealthUiState, onOpen: (String) -> Unit) {
    val rows = healthCheckTitles.mapNotNull { (id, title) ->
        val item = state.items.firstOrNull { it.id == id } ?: return@mapNotNull null
        val status = stringResource(when (item.status) {
            PermissionStatusUi.Available -> R.string.permission_status_ok
            PermissionStatusUi.Missing -> R.string.permission_status_missing
            PermissionStatusUi.Warning -> R.string.permission_status_warning
            PermissionStatusUi.Disabled -> R.string.permission_status_disabled
        })
        SystemHealthRow(
            id = id,
            title = title,
            status = status,
            detail = item.summary,
            healthy = item.status == PermissionStatusUi.Available,
        )
    }
    NexoSettingsSectionTitle("系统权限健康体检")
    NexoSettingsGroup {
        SystemHealthPanel("", rows, onOpen)
    }
}
