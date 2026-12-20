package io.github.mangi.nexo.agent.permission

import android.content.Context
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityHealth
import io.github.mangi.nexo.agent.accessibility.RootAccessibilityRecovery
import io.github.mangi.nexo.agent.device.AgentNotificationHistoryService
import io.github.mangi.nexo.agent.device.CalendarPermissions
import io.github.mangi.nexo.agent.device.DeviceLocationProvider
import io.github.mangi.nexo.agent.device.LocalNetworkPermission
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.device.deviceRuntime
import io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedServerClient
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime
import kotlinx.coroutines.CoroutineScope

internal fun <T> permissionHealthMonitor(
    context: Context,
    scope: CoroutineScope,
    project: (PermissionHealthSnapshot) -> T,
    publish: (T) -> Unit,
) = PermissionHealthMonitor(
    context, scope,
    reader = PermissionHealthReader(
        deviceRuntime, NexoAndroidPermissionRegistry, CalendarPermissions::granted,
        DeviceLocationProvider::accessState, AgentNotificationHistoryService.Companion::isEnabled,
        LocalNetworkPermission::accessState,
    ),
    rootChanges = RootAccess.state,
    wireless = WirelessAdbRuntime,
    health = AgentAccessibilityHealth,
    recovery = RootAccessibilityRecovery,
    client = NexoPrivilegedServerClient.default(),
    modeFlow = AgentPermissionPolicy::modeFlow,
    setMode = AgentPermissionPolicy::setMode,
    project = project,
    publish = publish,
)
