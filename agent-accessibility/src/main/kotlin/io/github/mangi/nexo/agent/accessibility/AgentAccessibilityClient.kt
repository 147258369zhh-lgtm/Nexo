package io.github.mangi.nexo.agent.accessibility

import android.view.Display
import io.github.mangi.nexo.agent.device.ScrollAmount
import io.github.mangi.nexo.agent.device.ScrollDirection
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayFocusObservation
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayGestureTarget
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease

interface AgentAccessibilityClient {
    fun queryMainText(query: TextWaitQuery, previous: Long?, waitMs: Long): TextWaitSample?
    fun displayChangeRevision(displayId: Int, previous: Long?, waitMs: Long): Long?
    fun currentPackageName(displayId: Int = Display.DEFAULT_DISPLAY): String?
    fun displaySize(displayId: Int = Display.DEFAULT_DISPLAY): Pair<Int, Int>?
    fun observeApplicationWindowFocus(displayId: Int): VirtualDisplayFocusObservation
    fun packageWindowVisibility(packageName: String): PackageWindowVisibility
    fun awaitPackageWindowGone(
        packageName: String,
        timeoutMillis: Long = 1_000L,
        minimumWaitMillis: Long = 160L,
        stableMillis: Long = 80L,
    ): Boolean

    fun captureNodeSnapshot(maxNodes: Int, displayId: Int = Display.DEFAULT_DISPLAY): NodeSnapshot?
    fun queryNodes(maxNodes: Int, displayId: Int = Display.DEFAULT_DISPLAY): List<UiNode>

    fun clickNode(
        snapshot: NodeSnapshot,
        index: Int,
        expectedLease: VirtualDisplayLease? = null,
    ): NodeActionResult

    fun longClickNode(
        snapshot: NodeSnapshot,
        index: Int,
        durationMs: Long,
        expectedLease: VirtualDisplayLease? = null,
    ): NodeActionResult

    fun scrollNode(
        snapshot: NodeSnapshot,
        index: Int,
        direction: ScrollDirection,
        amount: ScrollAmount = ScrollAmount.PAGE,
        expectedLease: VirtualDisplayLease? = null,
    ): ScrollActionResult

    fun scrollCurrent(
        direction: ScrollDirection,
        amount: ScrollAmount = ScrollAmount.PAGE,
        displayId: Int = Display.DEFAULT_DISPLAY,
        expectedLease: VirtualDisplayLease? = null,
    ): ScrollActionResult

    fun inputTextFocused(text: String, displayId: Int = Display.DEFAULT_DISPLAY): NodeActionResult
    fun setTextNode(
        snapshot: NodeSnapshot?,
        index: Int?,
        text: String,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): NodeActionResult

    fun pasteText(text: String, displayId: Int = Display.DEFAULT_DISPLAY): NodeActionResult
    fun imeEnter(displayId: Int = Display.DEFAULT_DISPLAY): NodeActionResult

    fun gestureTap(
        x: Float,
        y: Float,
        durationMs: Long = 50L,
        displayId: Int = Display.DEFAULT_DISPLAY,
        expectedLease: VirtualDisplayLease? = null,
        manualTarget: VirtualDisplayGestureTarget? = null,
    ): NodeActionResult

    fun gestureSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
        displayId: Int = Display.DEFAULT_DISPLAY,
        expectedLease: VirtualDisplayLease? = null,
        manualTarget: VirtualDisplayGestureTarget? = null,
    ): NodeActionResult

    fun globalActionResult(name: String): NodeActionResult
    fun copyToClipboard(text: String): NodeActionResult
    fun readClipboard(): ClipboardReadResult
    fun captureDisplayScreenshot(displayId: Int): ScreenshotCaptureResult
    fun captureScreenshotExcludingOverlays(
        excludedPackages: Set<String> = emptySet(),
        onWindowsSubmitted: (() -> Unit)? = null,
    ): ScreenshotCaptureResult

    fun showGestureTap(x: Int, y: Int, longPress: Boolean = false, durationMs: Int = 500)
    fun showGestureSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int)
}
