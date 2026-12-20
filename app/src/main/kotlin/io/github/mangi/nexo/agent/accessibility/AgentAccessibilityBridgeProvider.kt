package io.github.mangi.nexo.agent.accessibility

/**
 * Runs inside the dedicated `:accessibility` process alongside [AgentAccessibilityService].
 * Exposes an authenticated same-UID Binder to the main app process so UI task-swipe termination
 * on ColorOS does not drop Accessibility permissions.
 */
open class AgentAccessibilityBridgeProvider : AccessibilityBinderProvider(
    currentService = { AgentAccessibilityService.current() },
    health = { AgentAccessibilityHealth },
)
