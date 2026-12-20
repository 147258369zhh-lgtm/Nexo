package io.github.mangi.nexo.agent.device

import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.agent.accessibility.AccessibilityProtectionClient
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityBridge
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityHealth
import io.github.mangi.nexo.agent.accessibility.RootAccessibilityRecovery
import io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedServerClient
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime
import io.github.mangi.nexo.agent.permission.NexoAndroidPermissionRegistry
import io.github.mangi.nexo.agent.permission.SettingsRuntimeSnapshotStore
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.agent.tool.ToolCapabilityReader
import io.github.mangi.nexo.agent.voice.AgentVoiceRoute
import io.github.mangi.nexo.agent.voice.NexoVoiceInteractionService

internal val deviceRuntime = DeviceRuntimeReader(
    rootState = { RootAccess.state.value },
    frameworkConnected = { NexoApp.serviceInstance != null },
    wirelessState = { WirelessAdbRuntime.connectionSnapshot(it) },
    privilegedHealth = { NexoPrivilegedServerClient.default().currentHealth() },
)

internal val toolCapabilities by lazy {
    ToolCapabilityReader(
        device = deviceRuntime,
        permissions = NexoAndroidPermissionRegistry,
        accessibilityAvailable = { AgentAccessibilityBridge.isAvailable(it) },
        protectionEnabled = { AccessibilityProtectionClient.isEnabled(it) },
        canRecover = { RootAccessibilityRecovery.canRecover(it) },
        notificationsEnabled = AgentNotificationHistoryService.Companion::isEnabled,
        calendarGranted = CalendarPermissions::granted,
        voiceAvailable = { AgentVoiceRoute.isAvailable(it) },
    )
}

internal val settingsRuntime by lazy {
    SettingsRuntimeSnapshotStore(
        initial = AgentToolCapabilities(
            rootAvailable = RootAccess.state.value.isGranted,
            rootState = RootAccess.state.value,
        ),
        capabilities = { toolCapabilities.capture(it) },
        assistantActive = { NexoVoiceInteractionService.isDefaultAssistant(it) },
        accessibilityHealth = { AgentAccessibilityHealth.snapshot(it) },
        protectionEnabled = { AccessibilityProtectionClient.isEnabled(it) },
    )
}
