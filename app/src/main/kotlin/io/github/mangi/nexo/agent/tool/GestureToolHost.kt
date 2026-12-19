package io.github.mangi.nexo.agent.tool

import android.content.Context
import android.graphics.Rect
import io.github.mangi.nexo.agent.overlay.AgentHapticFeedback
import io.github.mangi.nexo.agent.overlay.AgentOverlayClearance
import io.github.mangi.nexo.agent.overlay.GestureIndicator
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault

internal fun AgentDeviceInteractionHandler(
    host: AgentDeviceInteractionHandler.Host,
    runIdProvider: () -> String,
    otpVault: OtpPlaceholderVault = OtpPlaceholderVault.Default,
    directInputText: ((String, Int) -> String)? = null,
): AgentDeviceInteractionHandler = AgentDeviceInteractionHandler(
    host, runIdProvider, MainDisplayFeedback, otpVault, directInputText,
)

private object MainDisplayFeedback : AgentDeviceInteractionHandler.Feedback {
    override fun <T> around(area: Rect, gesture: () -> T): T =
        AgentOverlayClearance.around(area, gesture)

    override fun tap(context: Context, x: Int, y: Int) {
        AgentHapticFeedback.perform(context, AgentHapticFeedback.Type.TAP)
        GestureIndicator.showTap(context, x, y)
    }

    override fun longPress(context: Context, x: Int, y: Int, durationMs: Int) {
        AgentHapticFeedback.perform(context, AgentHapticFeedback.Type.LONG_PRESS)
        GestureIndicator.showLongPress(context, x, y, durationMs)
    }

    override fun swipe(context: Context, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) {
        AgentHapticFeedback.perform(context, AgentHapticFeedback.Type.SWIPE)
        GestureIndicator.showSwipe(context, x1, y1, x2, y2, durationMs)
    }
}
