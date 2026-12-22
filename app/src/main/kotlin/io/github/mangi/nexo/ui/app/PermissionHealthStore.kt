package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.permission.normalizePairingCode
import io.github.mangi.nexo.agent.permission.permissionHealthMonitor
import io.github.mangi.nexo.agent.permission.PermissionHealthSnapshot
import android.content.Context
import io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedServerClient
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.accessibility.RootAccessibilityRecoveryStatus
import io.github.mangi.nexo.agent.device.DeviceLocationProvider
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime
import io.github.mangi.nexo.agent.permission.NexoAndroidPermissionRegistry
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedServerHealth
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier
import io.github.mangi.nexo.ui.model.DeviceRuntimeUi
import io.github.mangi.nexo.ui.model.PrivilegedControlUi
import io.github.mangi.nexo.ui.model.RootAccessibilityRecoveryUi
import io.github.mangi.nexo.ui.model.PermissionHealthItemUi
import io.github.mangi.nexo.ui.model.PermissionHealthUiState
import io.github.mangi.nexo.ui.model.PermissionStatusUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 权限健康检查；Root 授权状态变化时自动刷新。 */
internal class PermissionHealthStore(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext

    var permissionHealthState by mutableStateOf(PermissionHealthUiState(emptyList()))
        private set

    private var wirelessAdbBusy = false
    private var wirelessAdbMessage = ""
    private val monitorDelegate = lazy { permissionHealthMonitor(
        appContext, scope,
        project = { snapshot ->
            snapshot.buildPermissionHealthState(appContext).copy(
                wirelessAdb = wirelessAdbState(snapshot.runtime.wirelessAdb),
            )
        },
        publish = { permissionHealthState = it },
    ) }
    private val monitor by monitorDelegate

    fun startObserving() = monitor.observe()

    fun stopObserving() = monitor.stopObserving()

    fun refreshPermissionHealth() {
        if (monitorDelegate.isInitialized()) monitor.refresh()
    }

    fun pairWirelessAdb(code: String) {
        if (wirelessAdbBusy) return
        val normalized = normalizePairingCode(code)
        if (normalized == null) {
            wirelessAdbMessage = "请输入系统配对页显示的 6 位配对码"
            refreshPermissionHealth()
            return
        }
        wirelessAdbBusy = true
        wirelessAdbMessage = "正在发现本机配对服务"
        refreshPermissionHealth()
        scope.launch {
            val result = monitor.pair(normalized)
            val message = when (result) {
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbPairClient.PairResult.Paired -> "已配对并启用"
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbPairClient.PairResult.PairingServiceNotFound -> "未发现本机配对服务，请打开系统的无线调试配对码页面后重试"
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbPairClient.PairResult.InvalidCode -> "配对码格式无效"
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbPairClient.PairResult.Timeout -> "配对超时，请刷新系统配对码后重试"
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbPairClient.PairResult.TlsFailure -> "无线调试 TLS 配对失败，请确认系统配对页仍打开"
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbPairClient.PairResult.PairingRejected -> "系统拒绝了配对码，请刷新后重试"
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbPairClient.PairResult.ConnectionFailure -> "无法连接系统配对服务"
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbPairClient.PairResult.InvalidPort -> "系统配对服务端口无效"
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbPairClient.PairResult.UnsupportedIdentity -> "Android Keystore 无法创建无线调试身份"
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbPairClient.PairResult.LocalNetworkPermissionRequired -> "请先在系统权限中允许 Nexo 访问本地网络"
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbPairClient.PairResult.ProtocolFailure -> "无线调试配对协议响应无效"
            }
            wirelessAdbBusy = false
            wirelessAdbMessage = message
            refreshPermissionHealth()
        }
    }

    fun setWirelessAdbEnabled(enabled: Boolean) {
        scope.launch {
            monitor.enableWirelessAdb(enabled)
            wirelessAdbMessage = if (enabled) "无线 ADB 控制已启用" else "无线 ADB 控制已停用"
            refreshPermissionHealth()
        }
    }

    fun checkWirelessAdb() {
        if (wirelessAdbBusy) return
        wirelessAdbBusy = true
        refreshPermissionHealth()
        scope.launch {
            val result = monitor.checkWirelessAdb()
            val message = when (result) {
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime.ConnectionResult.Connected -> "无线调试连接正常"
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime.ConnectionResult.Revoked,
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime.ConnectionResult.Disabled -> "无线 ADB 控制未启用"
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime.ConnectionResult.NotPaired -> "尚未配对本机"
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime.ConnectionResult.IdentityUnavailable -> "配对身份不可用，请重新配对"
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime.ConnectionResult.LocalNetworkPermissionRequired -> "无线调试需要本地网络权限，请先允许 Nexo 访问本地网络"
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime.ConnectionResult.NotDiscovered -> "未发现无线调试连接服务，请确认系统无线调试已开启"
                io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime.ConnectionResult.ConnectionFailed -> "无线调试连接失败，请确认系统授权仍有效"
            }
            wirelessAdbBusy = false
            wirelessAdbMessage = message
            refreshPermissionHealth()
        }
    }

    fun forgetWirelessAdb() {
        scope.launch {
            val removed = monitor.forgetWirelessAdb()
            wirelessAdbMessage = if (removed) "已移除本机配对身份" else "配对身份清理未完成，请重试"
            refreshPermissionHealth()
        }
    }

    private fun wirelessAdbState(adb: WirelessAdbRuntime.ConnectionSnapshot): io.github.mangi.nexo.ui.model.WirelessAdbUi {
        return io.github.mangi.nexo.ui.model.WirelessAdbUi(
            paired = adb.paired,
            enabled = adb.enabled,
            connected = adb.connected,
            busy = wirelessAdbBusy,
            message = wirelessAdbMessage,
        )
    }

    fun setRootAccessibilityRecovery(enabled: Boolean) {
        scope.launch {
            monitor.enableRecovery(enabled)
            refreshPermissionHealth()
        }
    }

    fun retryRootAccessibilityRecovery(): Boolean {
        return monitor.retryRecovery()
    }

    fun setAgentPermissionMode(mode: AgentPermissionMode) {
        scope.launch {
            monitor.updateMode(mode)
        }
    }
}

private fun PermissionStatusUi.sortPriority(): Int = when (this) {
    PermissionStatusUi.Missing -> 0
    PermissionStatusUi.Warning -> 1
    PermissionStatusUi.Disabled -> 2
    PermissionStatusUi.Available -> 3
}

internal fun List<PermissionHealthItemUi>.sortedByActionPriority(): List<PermissionHealthItemUi> =
    withIndex()
        .sortedWith(compareBy<IndexedValue<PermissionHealthItemUi>>({ it.value.status.sortPriority() }, { it.index }))
        .map { it.value }

private fun PermissionHealthSnapshot.buildPermissionHealthState(context: Context): PermissionHealthUiState {
    val accessibilityItem = accessibilityPermissionHealthItem(context, accessibility).let { raw ->
        raw.copy(
            summary = when (raw.status) {
                PermissionStatusUi.Warning -> "服务已断开"
                else -> ""
            },
            requiredForCore = true,
        )
    }
    val localNetworkItem = localNetworkPermissionHealthItem(context, localNetwork)?.copy(
        summary = "",
        requiredForCore = true,
    )
    val privilegedControl = buildPrivilegedControlUi(
        health = runtime.privilegedServer,
        activeTier = activeTier,
        rootGranted = rootEnabled,
        rootRevoked = rootRevoked,
        wirelessAdbReady = runtime.wirelessAdb.paired && runtime.wirelessAdb.enabled,
        wirelessAdbRevoked = wirelessAdbRevoked,
        accessibilityAvailable = accessibilityItem.status == PermissionStatusUi.Available,
    )

    val coreItems = listOfNotNull(
        PermissionHealthItemUi(
            id = "background",
            title = context.getString(R.string.state_background_running_permission_dde21b),
            summary = "",
            status = if (backgroundRunningEnabled) PermissionStatusUi.Available else PermissionStatusUi.Missing,
            primaryActionLabel = if (backgroundRunningEnabled) null else context.getString(R.string.state_ui_to_open_13ec17),
            requiredForCore = true,
        ),
        PermissionHealthItemUi(
            id = "overlay",
            title = context.getString(R.string.state_floating_window_permissions_076b77),
            summary = "",
            status = if (overlayEnabled) PermissionStatusUi.Available else PermissionStatusUi.Missing,
            primaryActionLabel = if (overlayEnabled) null else context.getString(R.string.state_ui_to_authorize_762ec4),
            requiredForCore = true,
        ),
        PermissionHealthItemUi(
            id = "notifications",
            title = context.getString(R.string.capability_notifications_title),
            summary = "",
            status = if (notificationsEnabled) PermissionStatusUi.Available else PermissionStatusUi.Disabled,
            primaryActionLabel = if (notificationsEnabled) null else context.getString(R.string.state_ui_to_open_13ec17),
            requiredForCore = true,
        ),
        io.github.mangi.nexo.agent.runtime.RunProgressPresentation.health(context)?.let { health ->
            PermissionHealthItemUi(
                id = "live_updates",
                title = "实时进度 · Live Updates",
                summary = (if (health.permitted) "系统已允许" else "系统未允许") +
                    (if (health.eligible) " · 通知符合提升条件" else " · 通知未通过特征检查") +
                    (if (health.promoted) " · 正在展示" else ""),
                status = if (health.permitted && health.eligible) PermissionStatusUi.Available else PermissionStatusUi.Disabled,
                primaryActionLabel = "通知设置",
                requiredForCore = false,
            )
        },
        PermissionHealthItemUi(
            id = "exact_alarm",
            title = "精确闹钟",
            summary = "",
            status = if (exactAlarmGranted) PermissionStatusUi.Available else PermissionStatusUi.Missing,
            primaryActionLabel = if (exactAlarmGranted) null else context.getString(R.string.state_ui_to_open_13ec17),
            requiredForCore = true,
        ),
        accessibilityItem,
        localNetworkItem,
    ).sortedByActionPriority()

    val commonCapabilityItems = listOf(
        PermissionHealthItemUi(
            id = "microphone",
            title = context.getString(R.string.compat_microphone_title),
            summary = "",
            status = if (microphoneEnabled) PermissionStatusUi.Available else PermissionStatusUi.Missing,
            primaryActionLabel = if (microphoneEnabled) null else context.getString(R.string.state_ui_to_authorize_762ec4),
            requiredForCore = false,
        ),
        PermissionHealthItemUi(
            id = "location",
            title = context.getString(R.string.state_location_permissions_b53f9c),
            summary = when (locationAccess) {
                DeviceLocationProvider.AccessState.FOREGROUND_ONLY -> "仅前台可用"
                DeviceLocationProvider.AccessState.DISABLED -> "定位服务未开"
                else -> ""
            },
            status = when (locationAccess) {
                DeviceLocationProvider.AccessState.DENIED -> PermissionStatusUi.Missing
                DeviceLocationProvider.AccessState.FOREGROUND_ONLY -> PermissionStatusUi.Warning
                DeviceLocationProvider.AccessState.DISABLED -> PermissionStatusUi.Disabled
                DeviceLocationProvider.AccessState.AVAILABLE -> PermissionStatusUi.Available
            },
            primaryActionLabel = when (locationAccess) {
                DeviceLocationProvider.AccessState.DENIED -> context.getString(R.string.state_ui_to_authorize_762ec4)
                DeviceLocationProvider.AccessState.FOREGROUND_ONLY -> context.getString(R.string.state_ui_go_to_settings_1f2998)
                DeviceLocationProvider.AccessState.DISABLED -> context.getString(R.string.state_ui_to_open_13ec17)
                DeviceLocationProvider.AccessState.AVAILABLE -> null
            },
            requiredForCore = false,
        ),
        PermissionHealthItemUi(
            id = "calendar",
            title = "日历访问",
            summary = "",
            status = if (calendarGranted) PermissionStatusUi.Available else PermissionStatusUi.Missing,
            primaryActionLabel = if (calendarGranted) null else "授权",
            requiredForCore = false,
        ),
        PermissionHealthItemUi(
            id = "all_files",
            title = "所有文件访问",
            summary = "",
            status = if (allFilesGranted) PermissionStatusUi.Available else PermissionStatusUi.Missing,
            primaryActionLabel = if (allFilesGranted) null else "设置",
            requiredForCore = false,
        ),
        PermissionHealthItemUi(
            id = "usage_access",
            title = context.getString(R.string.state_usage_access_20f1f8),
            summary = "",
            status = if (usageAccessEnabled) PermissionStatusUi.Available else PermissionStatusUi.Missing,
            primaryActionLabel = if (usageAccessEnabled) null else context.getString(R.string.state_ui_to_authorize_762ec4),
            requiredForCore = false,
        ),
        PermissionHealthItemUi(
            id = "notification_history",
            title = context.getString(R.string.state_notice_of_use_rights_1ae29a),
            summary = "",
            status = if (notificationHistoryEnabled) PermissionStatusUi.Available else PermissionStatusUi.Missing,
            primaryActionLabel = if (notificationHistoryEnabled) null else context.getString(R.string.state_ui_to_authorize_762ec4),
            requiredForCore = false,
        ),
        PermissionHealthItemUi(
            id = "app_list",
            title = context.getString(R.string.state_application_list_reading_135f16),
            summary = "",
            status = if (appListEnabled) PermissionStatusUi.Available else PermissionStatusUi.Missing,
            primaryActionLabel = if (appListEnabled) null else context.getString(R.string.state_ui_to_open_13ec17),
            requiredForCore = false,
        ),
        notificationPolicyPermissionHealthItem(notificationPolicyGranted),
        PermissionHealthItemUi(
            id = "write_settings",
            title = "修改系统设置",
            summary = "",
            status = if (writeSettingsGranted) PermissionStatusUi.Available else PermissionStatusUi.Missing,
            primaryActionLabel = if (writeSettingsGranted) null else "设置",
            requiredForCore = false,
        ),
    ).sortedByActionPriority()

    val advancedRuntimeItems = individualGrants
        .map { (spec, granted) ->
            PermissionHealthItemUi(
                id = "${NexoAndroidPermissionRegistry.INDIVIDUAL_PERMISSION_PREFIX}${spec.permission}",
                title = spec.title,
                summary = "",
                status = if (granted) PermissionStatusUi.Available else PermissionStatusUi.Missing,
                primaryActionLabel = if (granted) null else "授权",
                requiredForCore = false,
            )
        }
        .sortedByActionPriority()

    return PermissionHealthUiState(
        agentPermissionMode = permissionMode,
        privilegedControl = privilegedControl,
        rootAccessibilityRecovery = RootAccessibilityRecoveryUi(
            enabled = recovery.enabled,
            canToggle = canToggleRecovery,
            canRetry = canRetryRecovery,
            summary = context.getString(when {
                !rootEnabled -> R.string.recovery_root_required
                else -> when (recovery.status) {
                    RootAccessibilityRecoveryStatus.OFF -> R.string.recovery_summary_off
                    RootAccessibilityRecoveryStatus.READY -> R.string.recovery_summary_ready
                    RootAccessibilityRecoveryStatus.ROOT_REQUIRED -> R.string.recovery_root_required
                    RootAccessibilityRecoveryStatus.NOT_CONFIGURED -> R.string.recovery_not_configured
                    RootAccessibilityRecoveryStatus.MANUAL_REQUIRED -> R.string.recovery_manual_required
                    RootAccessibilityRecoveryStatus.RECOVERING -> R.string.recovery_in_progress
                    RootAccessibilityRecoveryStatus.WAITING -> R.string.recovery_waiting
                    RootAccessibilityRecoveryStatus.EXHAUSTED -> R.string.recovery_exhausted
                    RootAccessibilityRecoveryStatus.UNCONFIRMED -> R.string.recovery_unconfirmed
                    RootAccessibilityRecoveryStatus.SAVE_FAILED -> R.string.recovery_save_failed
                    RootAccessibilityRecoveryStatus.FAILED -> R.string.recovery_failed
                }
            }),
        ),
        runtime = DeviceRuntimeUi(
            androidVersion = context.getString(R.string.compat_os_version, runtime.androidRelease, runtime.sdkInt),
            device = "${runtime.manufacturer} · ${runtime.model}",
            systemBuild = context.getString(R.string.compat_system_build, runtime.systemBuild),
            mode = context.getString(
                if (rootEnabled) R.string.compat_mode_root else R.string.compat_mode_standard,
                runtime.targetSdkInt,
            ),
        ),
        items = coreItems + commonCapabilityItems + advancedRuntimeItems,
    )
}

internal fun buildPrivilegedControlUi(
    health: PrivilegedServerHealth,
    activeTier: PrivilegedTier,
    rootGranted: Boolean,
    rootRevoked: Boolean,
    wirelessAdbReady: Boolean,
    wirelessAdbRevoked: Boolean,
    accessibilityAvailable: Boolean,
): PrivilegedControlUi = PrivilegedControlUi(
    activeTier = activeTier,
    serverState = health.state,
    serverTier = health.tier,
    lastError = health.lastError,
    rootGranted = rootGranted,
    rootRevoked = rootRevoked || health.isTierRevoked(PrivilegedTier.TIER_1_ROOT),
    wirelessAdbReady = wirelessAdbReady,
    wirelessAdbRevoked = wirelessAdbRevoked || health.isTierRevoked(PrivilegedTier.TIER_2_WIRELESS_ADB),
    accessibilityAvailable = accessibilityAvailable,
    uid = health.uid,
    pid = health.pid,
    transport = health.transport,
)

internal fun notificationPolicyPermissionHealthItem(granted: Boolean) = PermissionHealthItemUi(
    id = "notification_policy",
    title = "勿扰访问",
    summary = "",
    status = if (granted) PermissionStatusUi.Available else PermissionStatusUi.Missing,
    primaryActionLabel = if (granted) null else "设置",
    requiredForCore = false,
)

internal fun reconnectControlChannel(context: Context): PrivilegedServerHealth {
    val client = NexoPrivilegedServerClient.default()
    val target = client.activeTier(context)
    if (target.isPrivilegedDaemonCapable && !client.isTierRevoked(target)) {
        client.onTierGranted(target)
    }
    return client.ensureConnected(context)
}

internal fun updateControlChannel(tier: PrivilegedTier, revoke: Boolean) {
    val client = NexoPrivilegedServerClient.default()
    if (revoke) {
        client.revokeTier(tier, reason = "user_revoked_${tier.wireName}")
    } else {
        client.onTierGranted(tier)
    }
}
