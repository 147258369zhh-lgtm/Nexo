package io.github.mangi.nexo.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import io.github.mangi.nexo.agent.device.ScrollAmount
import io.github.mangi.nexo.agent.device.ScrollDirection
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayFocusObservation
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayGestureTarget
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

open class AgentAccessibilityService : AccessibilityService(), AccessibilityNodeHost {
    override val platformService: AccessibilityService get() = this

    private val mainThread = AccessibilityMainThread()
    override val serviceToken = SERVICE_TOKENS.incrementAndGet()

    private val windowMonitor = AccessibilityWindows(this)
    private val windowContentGenerations = AccessibilityWindowGenerations()
    private val textWaitSignal = TextWaitSignal()

    private val cachedSnapshots = object : LinkedHashMap<String, NodeSnapshot>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, NodeSnapshot>?): Boolean = size > 12
    }

    internal val nodeCollector = AccessibilityNodeTreeCollector(this)
    private val actionExecutor = AccessibilityActionExecutor(this, nodeCollector, mainThread)
    internal val scrollEngine = AccessibilityScrollEngine(this, nodeCollector, actionExecutor)
    internal val screenshotCapturer = AccessibilityScreenshotCapturer(this)

    override fun onServiceConnected() {
        instance = this
        // ColorOS / Android 15+ may strip flags across process restarts; safely assert them after bind.
        runCatching {
            serviceInfo?.let { info ->
                val desired = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                if ((info.flags and desired) != desired) {
                    info.flags = info.flags or desired
                    serviceInfo = info
                }
            }
        }
        AgentAccessibilityHealth.onConnected(this)
        RootAccessibilityRecovery.markUserAuthorized(this)
        RootAccessibilityRecovery.clearPendingAfterUserConnection(this)
        runCatching { contentResolver.notifyChange(AgentAccessibilityBridge.stateUri(this), null) }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearCurrentInstance(AccessibilityDisconnectReason.UNBOUND)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearCurrentInstance(AccessibilityDisconnectReason.DESTROYED)
        scrollEngine.shutdown()
        super.onDestroy()
    }

    private fun clearCurrentInstance(reason: AccessibilityDisconnectReason) {
        if (instance === this) {
            instance = null
            AgentAccessibilityHealth.onDisconnected(this, reason)
            runCatching { contentResolver.notifyChange(AgentAccessibilityBridge.stateUri(this), null) }
        }
        synchronized(cachedSnapshots) { cachedSnapshots.clear() }
        scrollEngine.clearState()
        textWaitSignal.onChange(Display.DEFAULT_DISPLAY)
        windowMonitor.signalWindowChanged()
    }

    override fun isCurrentInstance(): Boolean = instance === this

    override fun cacheSnapshot(snapshot: NodeSnapshot) {
        synchronized(cachedSnapshots) { cachedSnapshots[snapshot.id] = snapshot }
    }

    internal fun findCachedSnapshot(snapshotId: String): NodeSnapshot? =
        synchronized(cachedSnapshots) { cachedSnapshots[snapshotId] }

    override fun windowContentGeneration(windowId: Int): Long =
        windowContentGenerations.generation(windowId)

    internal fun showGestureOverlayTap(x: Int, y: Int, longPress: Boolean, durationMs: Int) {
        if (longPress) io.github.mangi.nexo.agent.overlay.GestureIndicator.showLongPress(this, x, y, durationMs)
        else io.github.mangi.nexo.agent.overlay.GestureIndicator.showTap(this, x, y)
    }

    internal fun showGestureOverlaySwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) {
        io.github.mangi.nexo.agent.overlay.GestureIndicator.showSwipe(this, x1, y1, x2, y2, durationMs)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        when (event?.eventType) {
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            -> {
                windowContentGenerations.bump(event.windowId)
                textWaitSignal.onChange(event.displayId)
                windowMonitor.signalWindowChanged()
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                windowContentGenerations.bump(event.windowId)
                textWaitSignal.onChange(event.displayId)
                scrollEngine.observeScrollEvent(event)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED,
            -> {
                windowContentGenerations.bump(event.windowId)
                textWaitSignal.onChange(event.displayId)
            }
        }
    }

    override fun onInterrupt() = Unit

    fun captureNodeSnapshot(
        maxNodes: Int,
        displayId: Int = Display.DEFAULT_DISPLAY,
        cacheSnapshot: Boolean = true,
    ): NodeSnapshot? = nodeCollector.captureNodeSnapshot(maxNodes, displayId, cacheSnapshot)

    fun queryNodes(
        maxNodes: Int,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): List<UiNode> = captureNodeSnapshot(maxNodes, displayId, cacheSnapshot = false)?.nodes.orEmpty()

    internal fun queryMainText(query: TextWaitQuery, previous: Long?, waitMs: Long): TextWaitSample? =
        nodeCollector.queryMainText(query, previous, waitMs, textWaitSignal)

    internal fun displayChangeRevision(displayId: Int, previous: Long?, waitMs: Long): Long? =
        try {
            textWaitSignal.beforeScan(previous, waitMs, displayId)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }

    fun currentPackageName(displayId: Int = Display.DEFAULT_DISPLAY): String? =
        runCatching { nodeCollector.activeRootOnDisplay(displayId)?.packageName?.toString() }.getOrNull()

    internal fun observeApplicationWindowFocus(displayId: Int): VirtualDisplayFocusObservation = runCatching {
        val displayWindows = if (displayId == Display.DEFAULT_DISPLAY) {
            windows
        } else {
            windowsOnAllDisplays.get(displayId)
        } ?: return@runCatching VirtualDisplayFocusObservation.UNAVAILABLE
        if (displayWindows.any { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }) {
            VirtualDisplayFocusObservation.FOCUSED_APPLICATION_WINDOW
        } else {
            VirtualDisplayFocusObservation.NO_FOCUSED_APPLICATION_WINDOW
        }
    }.getOrDefault(VirtualDisplayFocusObservation.UNAVAILABLE)

    override fun displaySize(displayId: Int): Pair<Int, Int>? = runCatching {
        if (displayId != Display.DEFAULT_DISPLAY) {
            val dm = getSystemService(DisplayManager::class.java)
            val targetDisplay = dm?.getDisplay(displayId)
            if (targetDisplay != null) {
                val point = Point()
                @Suppress("DEPRECATION")
                targetDisplay.getRealSize(point)
                if (point.x > 0 && point.y > 0) return@runCatching point.x to point.y
            }
        }
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val point = Point()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealSize(point)
        if (point.x > 0 && point.y > 0) point.x to point.y else null
    }.getOrNull()

    internal fun packageWindowVisibility(packageName: String): PackageWindowVisibility =
        windowMonitor.packageWindowVisibility(packageName)

    fun awaitPackageWindowGone(
        packageName: String,
        timeoutMillis: Long = 1_000L,
        minimumWaitMillis: Long = 160L,
        stableMillis: Long = 80L,
    ): Boolean = windowMonitor.awaitPackageWindowGone(packageName, timeoutMillis, minimumWaitMillis, stableMillis)

    internal fun clickNode(
        snapshot: NodeSnapshot,
        index: Int,
        expectedLease: VirtualDisplayLease? = null,
        verifyLeaseInProcess: Boolean = true,
    ): NodeActionResult = actionExecutor.clickNode(
        snapshot, index, accessibilityDispatchGuard(expectedLease, verifyLeaseInProcess),
    )

    internal fun longClickNode(
        snapshot: NodeSnapshot,
        index: Int,
        durationMs: Long,
        expectedLease: VirtualDisplayLease? = null,
        verifyLeaseInProcess: Boolean = true,
    ): NodeActionResult = actionExecutor.longClickNode(
        snapshot, index, durationMs, accessibilityDispatchGuard(expectedLease, verifyLeaseInProcess),
    )

    internal fun scrollNode(
        snapshot: NodeSnapshot,
        index: Int,
        direction: ScrollDirection,
        amount: ScrollAmount = ScrollAmount.PAGE,
        expectedLease: VirtualDisplayLease? = null,
        verifyLeaseInProcess: Boolean = true,
    ): ScrollActionResult = scrollEngine.scrollNode(
        snapshot, index, direction, amount, accessibilityDispatchGuard(expectedLease, verifyLeaseInProcess),
    )

    internal fun scrollCurrent(
        direction: ScrollDirection,
        amount: ScrollAmount = ScrollAmount.PAGE,
        displayId: Int = Display.DEFAULT_DISPLAY,
        expectedLease: VirtualDisplayLease? = null,
        verifyLeaseInProcess: Boolean = true,
    ): ScrollActionResult = scrollEngine.scrollCurrent(
        direction, amount, displayId, accessibilityDispatchGuard(expectedLease, verifyLeaseInProcess),
    )

    fun inputTextFocused(text: String, displayId: Int = Display.DEFAULT_DISPLAY): NodeActionResult =
        actionExecutor.inputTextFocused(text, displayId)

    fun setTextNode(
        snapshot: NodeSnapshot?,
        index: Int?,
        text: String,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): NodeActionResult = actionExecutor.setTextNode(snapshot, index, text, displayId)

    fun pasteText(text: String, displayId: Int = Display.DEFAULT_DISPLAY): NodeActionResult =
        actionExecutor.pasteText(text, displayId)

    fun imeEnter(displayId: Int = Display.DEFAULT_DISPLAY): NodeActionResult =
        actionExecutor.imeEnter(displayId)

    internal fun gestureTap(
        x: Float,
        y: Float,
        durationMs: Long = 50,
        displayId: Int = Display.DEFAULT_DISPLAY,
        expectedLease: VirtualDisplayLease? = null,
        manualTarget: VirtualDisplayGestureTarget? = null,
        verifyLeaseInProcess: Boolean = true,
    ): NodeActionResult = actionExecutor.gestureTap(
        x, y, durationMs, displayId, accessibilityDispatchGuard(expectedLease, verifyLeaseInProcess, manualTarget),
    )

    internal fun gestureSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
        displayId: Int = Display.DEFAULT_DISPLAY,
        expectedLease: VirtualDisplayLease? = null,
        manualTarget: VirtualDisplayGestureTarget? = null,
        verifyLeaseInProcess: Boolean = true,
    ): NodeActionResult = actionExecutor.gestureSwipe(
        x1, y1, x2, y2, durationMs, displayId, accessibilityDispatchGuard(expectedLease, verifyLeaseInProcess, manualTarget),
    )

    fun globalActionResult(name: String): NodeActionResult = actionExecutor.globalActionResult(name)

    fun globalAction(name: String): Boolean = globalActionResult(name).ok

    fun copyToClipboard(text: String): NodeActionResult = actionExecutor.copyToClipboard(text)

    fun readClipboard(): ClipboardReadResult = actionExecutor.readClipboard()

    fun statusJson(): JSONObject = JSONObject().put("available", true).put("package", currentPackageName().orEmpty())

    fun captureDisplayScreenshot(displayId: Int): ScreenshotCaptureResult =
        screenshotCapturer.captureDisplayScreenshot(displayId)

    fun captureScreenshotExcludingOverlays(
        excludedPackages: Set<String> = emptySet(),
        onWindowsSubmitted: (() -> Unit)? = null,
    ): ScreenshotCaptureResult = screenshotCapturer.captureScreenshotExcludingOverlays(excludedPackages, onWindowsSubmitted)

    override fun <T> runOnMainSync(block: () -> T): T? = mainThread.runOnMainSync(block)

    companion object {
        private val SERVICE_TOKENS = AtomicLong(0)

        @Volatile
        private var instance: AgentAccessibilityService? = null

        fun current(): AgentAccessibilityService? = instance

        fun isAvailable(): Boolean = instance != null
    }
}
