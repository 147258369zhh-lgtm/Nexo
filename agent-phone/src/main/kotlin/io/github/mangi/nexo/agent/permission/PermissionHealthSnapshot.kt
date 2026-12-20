package io.github.mangi.nexo.agent.permission

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.provider.Settings
import io.github.mangi.nexo.agent.accessibility.AccessibilityConnectionHealth
import io.github.mangi.nexo.agent.accessibility.AccessibilityHealthSnapshot
import io.github.mangi.nexo.agent.accessibility.RootAccessibilityRecoveryState
import io.github.mangi.nexo.agent.accessibility.RootAccessibilityRecoveryStatus
import io.github.mangi.nexo.agent.device.DeviceLocationProvider
import io.github.mangi.nexo.agent.device.DeviceRuntimeReader
import io.github.mangi.nexo.agent.device.DeviceRuntimeSnapshot
import io.github.mangi.nexo.agent.device.LocalNetworkPermission
import io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedServerClient
import io.github.mangi.nexo.agent.tool.AgentPersonalContextTools
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier

class PermissionHealthSnapshot internal constructor(
    val runtime: DeviceRuntimeSnapshot,
    val permissionMode: AgentPermissionMode,
    val backgroundRunningEnabled: Boolean,
    val overlayEnabled: Boolean,
    val appListEnabled: Boolean,
    val microphoneEnabled: Boolean,
    val notificationsEnabled: Boolean,
    val calendarGranted: Boolean,
    val locationAccess: DeviceLocationProvider.AccessState,
    val notificationHistoryEnabled: Boolean,
    val usageAccessEnabled: Boolean,
    val exactAlarmGranted: Boolean,
    val writeSettingsGranted: Boolean,
    val allFilesGranted: Boolean,
    val recovery: RootAccessibilityRecoveryState,
    val accessibility: AccessibilityHealthSnapshot,
    val localNetwork: LocalNetworkPermission.AccessState,
    val activeTier: PrivilegedTier,
    val rootRevoked: Boolean,
    val wirelessAdbRevoked: Boolean,
    val notificationPolicyGranted: Boolean,
    val individualGrants: Map<IndividualRuntimePermissionSpec, Boolean>,
) {
    val rootEnabled get() = runtime.root.isGranted
    val canToggleRecovery get() = rootEnabled || recovery.enabled
    val canRetryRecovery get() = recovery.enabled && rootEnabled && recovery.status in setOf(
        RootAccessibilityRecoveryStatus.FAILED, RootAccessibilityRecoveryStatus.EXHAUSTED,
        RootAccessibilityRecoveryStatus.WAITING,
    )
}

class PermissionHealthReader(
    private val device: DeviceRuntimeReader,
    private val permissions: AndroidPermissionChecks,
    private val calendar: (Context, Boolean) -> Boolean,
    private val location: (Context) -> DeviceLocationProvider.AccessState,
    private val notificationHistory: (Context) -> Boolean,
    private val network: (Context) -> LocalNetworkPermission.AccessState,
) {
    internal fun capture(
        context: Context,
        mode: () -> AgentPermissionMode,
        recovery: () -> RootAccessibilityRecoveryState,
        health: AccessibilityConnectionHealth,
        client: NexoPrivilegedServerClient,
    ) = PermissionHealthSnapshot(
        runtime = device.capture(context),
        permissionMode = mode(),
        backgroundRunningEnabled = isIgnoringBatteryOptimizations(context),
        overlayEnabled = Settings.canDrawOverlays(context),
        appListEnabled = hasAppListAccess(context),
        microphoneEnabled = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
        notificationsEnabled = context.getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled(),
        calendarGranted = calendar(context, true),
        locationAccess = location(context),
        notificationHistoryEnabled = notificationHistory(context),
        usageAccessEnabled = AgentPersonalContextTools.hasUsageAccess(context),
        exactAlarmGranted = permissions.isExactAlarmGranted(context),
        writeSettingsGranted = permissions.isWriteSettingsGranted(context),
        allFilesGranted = permissions.isAllFilesGranted(),
        recovery = recovery(),
        accessibility = health.snapshot(context),
        localNetwork = network(context),
        activeTier = client.activeTier(context),
        rootRevoked = client.isTierRevoked(PrivilegedTier.TIER_1_ROOT),
        wirelessAdbRevoked = client.isTierRevoked(PrivilegedTier.TIER_2_WIRELESS_ADB),
        notificationPolicyGranted = permissions.isNotificationPolicyGranted(context),
        individualGrants = permissions.individualRuntimeSpecs
            .filterNot { it.permission in DEDUPED_RUNTIME_PERMISSIONS }
            .associateWith { permissions.isGranted(context, it.permission) },
    )
}

/** Runtime permissions already represented by dedicated top-level capability items. */
private val DEDUPED_RUNTIME_PERMISSIONS: Set<String> = setOf(
    Manifest.permission.RECORD_AUDIO,
    Manifest.permission.ACCESS_FINE_LOCATION,
    Manifest.permission.ACCESS_COARSE_LOCATION,
    Manifest.permission.READ_CALENDAR,
    Manifest.permission.WRITE_CALENDAR,
    Manifest.permission.POST_NOTIFICATIONS,
)

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    return powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: false
}

private fun hasAppListAccess(context: Context): Boolean {
    return try {
        val pm = context.packageManager
        val packages = pm.getInstalledPackages(0)
        packages.size > 10
    } catch (e: Exception) {
        false
    }
}
