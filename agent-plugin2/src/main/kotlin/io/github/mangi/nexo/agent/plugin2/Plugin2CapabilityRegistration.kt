package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.CapabilityAuthMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration

fun Plugin2Record.capabilityRegistration(safeMode: Boolean): UnifiedCapabilityRegistration {
    val operational = isOperational(safeMode)
    val health = when {
        safeMode -> UnifiedCapabilityRegistration.HEALTH_DISABLED
        trippedReason != null -> UnifiedCapabilityRegistration.HEALTH_DEGRADED
        !approved -> UnifiedCapabilityRegistration.HEALTH_NEEDS_AUTH
        !enabled -> UnifiedCapabilityRegistration.HEALTH_DISABLED
        else -> UnifiedCapabilityRegistration.HEALTH_READY
    }
    return UnifiedCapabilityRegistration(
        registrationId = "plugin2:$id",
        kind = CapabilityBusKind.PLUGIN2,
        displayName = manifest.name.resolve().ifBlank { id },
        namespace = "plugin",
        authMode = CapabilityAuthMode.NONE,
        enabled = operational,
        credentialConfigured = true,
        healthStatus = health,
        toolIds = manifest.contributes.tools.map { tool ->
            Plugin2Store.qualifyToolName(id, tool.id)
        },
        endpointSummary = manifest.runtime?.type ?: "ui",
        metadata = mapOf(
            "plugin_id" to id,
            "version" to version,
            "source_kind" to sourceKind,
        ),
    )
}
