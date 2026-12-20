package io.github.mangi.nexo.agent.tool

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.github.mangi.nexo.agent.device.DeviceRuntimeReader
import io.github.mangi.nexo.agent.device.RootAccessState
import io.github.mangi.nexo.agent.permission.AndroidPermissionChecks
import java.util.Locale

/** 每轮冻结的运行条件；不包含用户开关，也不触发授权请求。 */
data class AgentToolCapabilities(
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
    }
}

class ToolCapabilityReader(
    private val device: DeviceRuntimeReader,
    private val permissions: AndroidPermissionChecks,
    private val accessibilityAvailable: (Context) -> Boolean,
    private val protectionEnabled: (Context) -> Boolean,
    private val canRecover: (Context) -> Boolean,
    private val notificationsEnabled: (Context) -> Boolean,
    private val calendarGranted: (Context, Boolean) -> Boolean,
    private val voiceAvailable: (Context) -> Boolean,
) {
    fun capture(context: Context): AgentToolCapabilities {
        val runtime = device.capture(context)
        val root = runtime.root
        return AgentToolCapabilities(
            rootAvailable = root.isGranted,
            voiceRouteAvailable = { voiceAvailable(context) },
            rootState = root,
            lsposedAvailable = runtime.frameworkConnected,
            accessibilityAvailable = accessibilityAvailable(context),
            accessibilityRecoveryAvailable = (runtime.frameworkConnected &&
                protectionEnabled(context)) || canRecover(context),
            wirelessAdbAvailable = runtime.wirelessAdb.canAttempt,
            notificationsAllowed = notificationsEnabled(context),
            usageAllowed = AgentPersonalContextTools.hasUsageAccess(context),
            locationAllowed = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED,
            colorOs = AgentToolCapabilities.isColorOsDevice(),
            calendarReadable = calendarGranted(context, false),
            calendarWritable = calendarGranted(context, true),
            notificationPolicyAllowed = permissions.isNotificationPolicyGranted(context),
            grantedAndroidPermissions = permissions.runtimePermissions.filter { permission ->
                permissions.isGranted(context, permission)
            }.toSet(),
            flashlightAvailable = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH),
            hotspotAvailable = Build.VERSION.SDK_INT >= 36,
            nfcAvailable = context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC),
            nightLightAvailable = context.resources.getIdentifier("config_nightDisplayAvailable", "bool", "android").let { it != 0 && context.resources.getBoolean(it) },
        )
    }
}
