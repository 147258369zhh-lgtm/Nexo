package io.github.mangi.nexo.agent.accessibility

import io.github.mangi.nexo.agent.device.ScrollAmount
import io.github.mangi.nexo.agent.device.ScrollDirection
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayFocusObservation
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayGestureTarget
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease

internal class LocalAccessibilityClient(
    private val service: AccessibilityServiceEngine,
    private val execution: AccessibilityExecutionObserver,
) : AgentAccessibilityClient {
    private inline fun <T> trace(action: () -> T): T {
        execution.serviceEntered()
        return action().also {
            execution.replyReceived()
        }
    }

    override fun currentPackageName(displayId: Int): String? = trace { service.currentPackageName(displayId) }
    override fun displaySize(displayId: Int): Pair<Int, Int>? = trace { service.displaySize(displayId) }
    override fun observeApplicationWindowFocus(displayId: Int): VirtualDisplayFocusObservation =
        trace { service.observeApplicationWindowFocus(displayId) }

    override fun packageWindowVisibility(packageName: String): PackageWindowVisibility =
        trace { service.packageWindowVisibility(packageName) }

    override fun awaitPackageWindowGone(
        packageName: String,
        timeoutMillis: Long,
        minimumWaitMillis: Long,
        stableMillis: Long,
    ): Boolean = trace { service.awaitPackageWindowGone(packageName, timeoutMillis, minimumWaitMillis, stableMillis) }

    override fun captureNodeSnapshot(maxNodes: Int, displayId: Int): NodeSnapshot? =
        trace { service.captureNodeSnapshot(maxNodes, displayId) }

    override fun queryNodes(maxNodes: Int, displayId: Int): List<UiNode> =
        trace { service.queryNodes(maxNodes, displayId) }

    override fun queryMainText(query: TextWaitQuery, previous: Long?, waitMs: Long): TextWaitSample? =
        trace { service.queryMainText(query, previous, waitMs) }

    override fun displayChangeRevision(displayId: Int, previous: Long?, waitMs: Long): Long? =
        trace { service.displayChangeRevision(displayId, previous, waitMs) }

    override fun clickNode(
        snapshot: NodeSnapshot,
        index: Int,
        expectedLease: VirtualDisplayLease?,
    ): NodeActionResult = trace { service.clickNode(snapshot, index, expectedLease) }

    override fun longClickNode(
        snapshot: NodeSnapshot,
        index: Int,
        durationMs: Long,
        expectedLease: VirtualDisplayLease?,
    ): NodeActionResult = trace { service.longClickNode(snapshot, index, durationMs, expectedLease) }

    override fun scrollNode(
        snapshot: NodeSnapshot,
        index: Int,
        direction: ScrollDirection,
        amount: ScrollAmount,
        expectedLease: VirtualDisplayLease?,
    ): ScrollActionResult = trace { service.scrollNode(snapshot, index, direction, amount, expectedLease) }

    override fun scrollCurrent(
        direction: ScrollDirection,
        amount: ScrollAmount,
        displayId: Int,
        expectedLease: VirtualDisplayLease?,
    ): ScrollActionResult = trace { service.scrollCurrent(direction, amount, displayId, expectedLease) }

    override fun inputTextFocused(text: String, displayId: Int): NodeActionResult =
        trace { service.inputTextFocused(text, displayId) }

    override fun setTextNode(
        snapshot: NodeSnapshot?,
        index: Int?,
        text: String,
        displayId: Int,
    ): NodeActionResult = trace { service.setTextNode(snapshot, index, text, displayId) }

    override fun pasteText(text: String, displayId: Int): NodeActionResult =
        trace { service.pasteText(text, displayId) }

    override fun imeEnter(displayId: Int): NodeActionResult =
        trace { service.imeEnter(displayId) }

    override fun gestureTap(
        x: Float,
        y: Float,
        durationMs: Long,
        displayId: Int,
        expectedLease: VirtualDisplayLease?,
        manualTarget: VirtualDisplayGestureTarget?,
    ): NodeActionResult =
        trace { service.gestureTap(x, y, durationMs, displayId, expectedLease, manualTarget) }

    override fun gestureSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
        displayId: Int,
        expectedLease: VirtualDisplayLease?,
        manualTarget: VirtualDisplayGestureTarget?,
    ): NodeActionResult =
        trace { service.gestureSwipe(x1, y1, x2, y2, durationMs, displayId, expectedLease, manualTarget) }

    override fun globalActionResult(name: String): NodeActionResult =
        trace { service.globalActionResult(name) }

    override fun copyToClipboard(text: String): NodeActionResult =
        trace { service.copyToClipboard(text) }

    override fun readClipboard(): ClipboardReadResult = trace { service.readClipboard() }

    override fun captureDisplayScreenshot(displayId: Int): ScreenshotCaptureResult =
        trace { service.captureDisplayScreenshot(displayId) }

    override fun captureScreenshotExcludingOverlays(
        excludedPackages: Set<String>,
        onWindowsSubmitted: (() -> Unit)?,
    ): ScreenshotCaptureResult =
        trace { service.captureScreenshotExcludingOverlays(excludedPackages, onWindowsSubmitted) }

    override fun showGestureTap(x: Int, y: Int, longPress: Boolean, durationMs: Int) {
        service.showGestureOverlayTap(x, y, longPress, durationMs)
    }

    override fun showGestureSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) {
        service.showGestureOverlaySwipe(x1, y1, x2, y2, durationMs)
    }
}
