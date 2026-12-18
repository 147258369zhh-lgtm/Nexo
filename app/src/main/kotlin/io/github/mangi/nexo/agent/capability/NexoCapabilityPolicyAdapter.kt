package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedServerClient
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import io.github.zhh_lgtm.nexo.application.api.CapabilityPolicyEngine
import io.github.zhh_lgtm.nexo.application.api.ToolGrant
import io.github.zhh_lgtm.nexo.kernel.api.CapabilitySnapshot
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import io.github.zhh_lgtm.nexo.kernel.api.TaskId
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor

internal object NexoCapabilityPolicyAdapter {
    fun authorize(
        descriptor: ToolDescriptor,
        capabilities: AgentToolCapabilities,
        taskId: String,
        highRiskApproved: Boolean,
        now: Long = System.currentTimeMillis(),
        validUntil: Long = now + 60L * 60_000L,
        allowedTools: Set<String> = setOf(descriptor.id),
        allowedEffects: Set<EffectClass> = setOf(descriptor.effectClass),
        resolvedHostId: HostId? = null,
    ): CapabilityAuthorization {
        val hostId = resolvedHostId ?: hostId(descriptor.hostKind)
        val grant = ToolGrant(
            taskId = TaskId(taskId),
            hostId = hostId,
            hostKind = descriptor.hostKind,
            allowedTools = allowedTools,
            allowedEffects = allowedEffects,
            highRiskApproved = highRiskApproved,
            validUntil = validUntil,
        )
        return CapabilityPolicyEngine.authorize(descriptor, grant, snapshots(capabilities, hostId, descriptor), now)
    }

    private fun snapshots(
        capabilities: AgentToolCapabilities,
        hostId: HostId,
        descriptor: ToolDescriptor,
    ): List<CapabilitySnapshot> {
        val privilegedFallbackAvailable = capabilities.rootAvailable ||
            capabilities.wirelessAdbAvailable ||
            NexoPrivilegedServerClient.default().currentHealth().isAvailableForRpc
        val base = mutableListOf(
            snapshot(hostId, "device.root", capabilities.rootAvailable),
            snapshot(hostId, "device.lsposed", capabilities.lsposedAvailable),
            snapshot(hostId, "device.accessibility", capabilities.accessibilityAvailable || capabilities.accessibilityRecoveryAvailable),
            snapshot(hostId, "device.gui_control", capabilities.accessibilityAvailable ||
                capabilities.accessibilityRecoveryAvailable || privilegedFallbackAvailable),
            snapshot(hostId, "device.wireless_adb", capabilities.wirelessAdbAvailable),
            snapshot(hostId, "device.coloros", capabilities.colorOs),
            snapshot(hostId, "device.notifications", capabilities.notificationsAllowed || capabilities.rootAvailable),
            snapshot(hostId, "device.usage", capabilities.usageAllowed),
            snapshot(hostId, "device.location", capabilities.locationAllowed),
            snapshot(hostId, "calendar.read", capabilities.calendarReadable || capabilities.rootAvailable),
            snapshot(hostId, "calendar.write", capabilities.calendarWritable || capabilities.rootAvailable),
            snapshot(hostId, "device.notification_policy", capabilities.notificationPolicyAllowed || capabilities.rootAvailable),
        )
        val androidPermissions = linkedSetOf<String>().apply {
            addAll(io.github.mangi.nexo.agent.permission.NexoAndroidPermissionRegistry.runtimePermissions)
            descriptor.requiredCapabilities.filterTo(this) { it.startsWith("android.permission.") }
        }
        androidPermissions.forEach { permission ->
            base += snapshot(
                hostId,
                permission,
                capabilities.rootAvailable || permission in capabilities.grantedAndroidPermissions,
            )
        }
        return base
    }

    private fun snapshot(hostId: HostId, name: String, usable: Boolean) = CapabilitySnapshot(
        hostId = hostId,
        capability = name,
        available = usable,
        // Keep the three contract fields distinct: a missing OS/device capability is not
        // available, while an available capability is not necessarily currently granted.
        granted = usable,
        authorized = usable,
        backend = "native-android",
    )

    private fun hostId(kind: HostKind) = HostId(kind.name.lowercase().replace('_', '-'))
}
