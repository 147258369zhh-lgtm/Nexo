package io.github.mangi.nexo.agent.virtualdisplay

import android.content.Context
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityBridge
import io.github.mangi.nexo.agent.accessibility.NodeActionResult
import io.github.mangi.nexo.config.Prefs

internal object AppVirtualDisplayHost : VirtualDisplayController.Host {
    override fun enabled() = Prefs.isEnabled(Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED)
    override fun accessibilityAvailable(context: Context?) = AgentAccessibilityBridge.isAvailable(context)
    override fun currentPackage(context: Context?, displayId: Int) =
        AgentAccessibilityBridge.client(context)?.currentPackageName(displayId)

    override fun gesture(
        context: Context?, target: VirtualDisplayGestureTarget,
        x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int, swipe: Boolean,
    ): NodeActionResult? {
        val service = AgentAccessibilityBridge.client(context) ?: return null
        return if (swipe) {
            service.gestureSwipe(
                x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(),
                durationMs.toLong(), displayId = target.lease.displayId,
                expectedLease = target.lease, manualTarget = target,
            )
        } else {
            service.gestureTap(
                x2.toFloat(), y2.toFloat(), durationMs = durationMs.toLong(),
                displayId = target.lease.displayId,
                expectedLease = target.lease, manualTarget = target,
            )
        }
    }
}
