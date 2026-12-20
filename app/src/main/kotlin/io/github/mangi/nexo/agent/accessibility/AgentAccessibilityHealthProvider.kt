package io.github.mangi.nexo.agent.accessibility

import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySurfaceRegistry

open class AgentAccessibilityHealthProvider : AccessibilityHealthProvider(
    recovery = { RootAccessibilityRecovery },
    consumeSurface = { VirtualDisplaySurfaceRegistry.consume(it) },
    available = { AgentAccessibilityBridge.isAvailable(it) },
)
