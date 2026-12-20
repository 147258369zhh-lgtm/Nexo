package io.github.mangi.nexo.agent.accessibility

open class AgentAccessibilityService : AccessibilityServiceEngine(
    AccessibilityGuardFactory(::accessibilityDispatchGuard),
) {
    override fun onServiceConnected() {
        instance = this
        super.onServiceConnected()
        AgentAccessibilityHealth.onConnected(this)
        RootAccessibilityRecovery.markUserAuthorized(this)
        RootAccessibilityRecovery.clearPendingAfterUserConnection(this)
        runCatching { contentResolver.notifyChange(AgentAccessibilityBridge.stateUri(this), null) }
    }

    override fun isCurrentInstance(): Boolean = instance === this

    protected override fun disconnectIfCurrent(reason: AccessibilityDisconnectReason) {
        if (instance === this) {
            instance = null
            AgentAccessibilityHealth.onDisconnected(this, reason)
            runCatching { contentResolver.notifyChange(AgentAccessibilityBridge.stateUri(this), null) }
        }
    }

    override fun showGestureOverlayTap(x: Int, y: Int, longPress: Boolean, durationMs: Int) {
        if (longPress) io.github.mangi.nexo.agent.overlay.GestureIndicator.showLongPress(this, x, y, durationMs)
        else io.github.mangi.nexo.agent.overlay.GestureIndicator.showTap(this, x, y)
    }

    override fun showGestureOverlaySwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) {
        io.github.mangi.nexo.agent.overlay.GestureIndicator.showSwipe(this, x1, y1, x2, y2, durationMs)
    }

    companion object {
        @Volatile
        private var instance: AgentAccessibilityService? = null

        fun current(): AgentAccessibilityService? = instance

        fun isAvailable(): Boolean = instance != null
    }
}
