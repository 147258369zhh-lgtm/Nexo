package io.github.mangi.nexo.agent.tool

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityBridge
import io.github.mangi.nexo.agent.accessibility.AccessibilityProtectionClient
import io.github.mangi.nexo.agent.accessibility.RootAccessibilityRecovery
import io.github.mangi.nexo.agent.device.AgentNotificationHistoryService
import io.github.mangi.nexo.agent.device.RootAccessState
import io.github.mangi.nexo.agent.device.DeviceRuntimeSnapshot
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime
import io.github.mangi.nexo.agent.permission.NexoAndroidPermissionRegistry
import io.github.mangi.nexo.agent.voice.AgentVoiceRoute
import java.util.Locale

/** 每轮冻结的运行条件；不包含用户开关，也不触发授权请求。 */
internal data class AgentToolCapabilities(
    override val rootAvailable: Boolean,
    val rootState: RootAccessState? = null,
    override val lsposedAvailable: Boolean = false,
    override val accessibilityAvailable: Boolean = true,
    override val accessibilityRecoveryAvailable: Boolean = false,
    override val wirelessAdbAvailable: Boolean = false,
    override val notificationsAllowed: Boolean = true,
    override val usageAllowed: Boolean = true,
    override val locationAllowed: Boolean = true,
    override val colorOs: Boolean = true,
    override val calendarReadable: Boolean = true,
    override val calendarWritable: Boolean = true,
    override val notificationPolicyAllowed: Boolean = true,
    override val flashlightAvailable: Boolean = true,
    override val hotspotAvailable: Boolean = true,
    override val nfcAvailable: Boolean = true,
    override val nightLightAvailable: Boolean = true,
    override val grantedAndroidPermissions: Set<String> = emptySet(),
    private val voiceRouteAvailable: (() -> Boolean)? = null,
) : PhoneToolCapabilities {
    // Static descriptor builds have no live route; runtime captures resolve it only when voice is queried.
    override val voiceAvailable by lazy { voiceRouteAvailable?.invoke() ?: true }

    companion object {
        fun isColorOsDevice(): Boolean = Build.MANUFACTURER.lowercase(Locale.ROOT) in
            setOf("oppo", "oneplus", "realme")

        fun isWirelessAdbAvailable(context: Context): Boolean = WirelessAdbRuntime.canAttemptConnection(context)

        fun capture(context: Context): AgentToolCapabilities {
            val runtime = DeviceRuntimeSnapshot.capture(context)
            val root = runtime.root
            return AgentToolCapabilities(
                rootAvailable = root.isGranted,
                voiceRouteAvailable = { AgentVoiceRoute.isAvailable(context) },
                rootState = root,
                lsposedAvailable = runtime.frameworkConnected,
                accessibilityAvailable = AgentAccessibilityBridge.isAvailable(context),
                accessibilityRecoveryAvailable = (runtime.frameworkConnected &&
                    AccessibilityProtectionClient.isEnabled(context)) || RootAccessibilityRecovery.canRecover(context),
                wirelessAdbAvailable = runtime.wirelessAdb.canAttempt,
                notificationsAllowed = AgentNotificationHistoryService.isEnabled(context),
                usageAllowed = AgentPersonalContextTools.hasUsageAccess(context),
                locationAllowed = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                    context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED,
                colorOs = isColorOsDevice(),
                calendarReadable = io.github.mangi.nexo.agent.device.CalendarPermissions.granted(context, false),
                calendarWritable = io.github.mangi.nexo.agent.device.CalendarPermissions.granted(context, true),
                notificationPolicyAllowed = NexoAndroidPermissionRegistry.isNotificationPolicyGranted(context),
                grantedAndroidPermissions = NexoAndroidPermissionRegistry.runtimePermissions.filter { permission ->
                    NexoAndroidPermissionRegistry.isGranted(context, permission)
                }.toSet(),
                flashlightAvailable = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH),
                hotspotAvailable = Build.VERSION.SDK_INT >= 36,
                nfcAvailable = context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC),
                nightLightAvailable = context.resources.getIdentifier("config_nightDisplayAvailable", "bool", "android").let { it != 0 && context.resources.getBoolean(it) },
            )
        }
    }
}
