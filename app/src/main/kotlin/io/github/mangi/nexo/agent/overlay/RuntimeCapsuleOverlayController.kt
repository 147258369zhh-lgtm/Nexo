package io.github.mangi.nexo.agent.overlay

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.*
import android.view.WindowManager.LayoutParams
import android.widget.FrameLayout
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.github.mangi.nexo.R
import io.github.mangi.nexo.core.RuntimeThemeHost
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityService
import io.github.mangi.nexo.agent.runtime.*
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLifecycle
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.NexoUiContract
import io.github.mangi.nexo.core.safeLogType
import java.util.UUID
import kotlinx.coroutines.CoroutineScope

// WindowRecomposer starts at the window content root. Owners on its ComposeView children
// alone cannot be discovered when WindowManager attaches the stage on the next traversal.
internal fun runtimeOverlayStage(context: Context, owner: SavedStateRegistryOwner) =
    FrameLayout(context).apply {
        setViewTreeLifecycleOwner(owner)
        setViewTreeSavedStateRegistryOwner(owner)
        clipChildren = false
    }

/** Owns the runtime glow, capsule/virtual-display stage, and terminal result-card windows via [RuntimeOverlayViewFactory]. */
internal class RuntimeCapsuleOverlayController(
    private val context: Context,
    private val owner: SavedStateRegistryOwner,
    private val serviceScope: CoroutineScope,
    private val mainHandler: Handler,
    private val guiControl: GuiControlCoordinator,
    private val callbacks: Callbacks,
    private val overlayHost: OverlayHost = OverlayHost.shared,
) {
    interface Callbacks {
        fun shownRunId(): String?
        fun onPause(runId: String?)
        fun onResume()
        fun onStop(runId: String?)
        fun onSupplement(runId: String?, text: String)
        fun onDismissResult(runId: String?)
        fun onVirtualDisplayUpdated(snapshot: VirtualDisplaySnapshot) {}
        fun onKeepScreenOnChanged(enabled: Boolean) {}
    }

    val state: MutableState<AgentOverlayState> = mutableStateOf(AgentOverlayState.Initial)
    val virtualDisplayState: MutableState<VirtualDisplaySnapshot> = mutableStateOf(VirtualDisplaySnapshot.Inactive)
    var keepScreenOn: Boolean = false
        private set
    val hasActiveVirtualOperation: Boolean get() = vdActions.hasActiveOperation
    val isFullVirtualPreview: Boolean get() = fullVirtualPreview.value
    val isResultCardVisible: Boolean get() = resultCardView != null

    private val ownerId = "runtime-capsule-${UUID.randomUUID()}"
    private val fullVirtualPreview = mutableStateOf(false)
    private val capsuleExpanded = mutableStateOf(false)
    private val capsuleSupplementFocusable = mutableStateOf(false)
    private val capsuleYielded = mutableStateOf(false)
    private val restoreCapsule = Runnable { setCapsuleYielded(false) }
    private val overlayPrefs by lazy {
        context.applicationContext.getSharedPreferences(OVERLAY_PREFS_NAME, Context.MODE_PRIVATE)
    }

    private var destroyed = false
    private var overlayDesired = false
    private var userCollapsedSessionId: String? = null
    private var windowManager: WindowManager? = null
    private var stageView: FrameLayout? = null
    private var capsuleView: View? = null
    private var resultCardView: View? = null
    private var capsuleParams: LayoutParams? = null
    private var capsuleOffsetX: Int = 0
    private var capsuleOffsetY: Int? = null
    private var dragCarryX: Float = 0f
    private var dragCarryY: Float = 0f
    private var previewBack: Pair<OnBackInvokedDispatcher, OnBackInvokedCallback>? = null
    private var resultCardBack: Pair<OnBackInvokedDispatcher, OnBackInvokedCallback>? = null

    private val vdActions = RuntimeVirtualDisplayOverlayActions(
        context, serviceScope, mainHandler, guiControl,
        currentSnapshot = { virtualDisplayState.value },
        updateSnapshot = { chosen -> virtualDisplayState.value = chosen; callbacks.onVirtualDisplayUpdated(chosen) },
        onRequestResume = callbacks::onResume,
        onCloseFullPreview = { if (fullVirtualPreview.value) setFullVirtualPreview(false) },
        onDismissResult = callbacks::onDismissResult,
        isDestroyed = { destroyed },
    )

    private val clearanceHost = object : AgentOverlayClearance.Host {
        override fun capsuleTouchBounds(): Rect? = capsuleBoundsOnScreen()?.let { b ->
            val slop = dpToPx(CAPSULE_CLEARANCE_SLOP_DP)
            Rect(b.left - slop, b.top - slop, b.right + slop, b.bottom + slop)
        }
        override fun yieldCapsule() = setCapsuleYielded(true)
        override fun scheduleCapsuleRestore(delayMs: Long) { mainHandler.removeCallbacks(restoreCapsule); mainHandler.postDelayed(restoreCapsule, delayMs) }
        override fun cancelRestore() = mainHandler.removeCallbacks(restoreCapsule)
    }

    init {
        restoreSavedPosition()
        AgentOverlayClearance.attach(clearanceHost, overlayHost)
        overlayHost.register(
            OverlaySurface.RUNNING_CAPSULE, ownerId,
            onSuppressedChanged = { runOnMain(::syncSuppressedState) },
            onYieldChanged = { y -> runOnMain { applyCapsuleYielded(y) } },
        )
        overlayHost.register(OverlaySurface.VIRTUAL_DISPLAY_BAR, ownerId, onSuppressedChanged = { runOnMain(::syncSuppressedState) })
    }

    fun capsuleBoundsOnScreen(): Rect? {
        val view = capsuleView?.takeIf { it.isAttachedToWindow } ?: return null
        val loc = IntArray(2).also(view::getLocationOnScreen)
        return Rect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
    }

    fun bindDisplayedRun(runId: String?) {
        removeOverlayWindows()
        virtualDisplayState.value = if (runId != null) {
            VirtualDisplayController.selectRun(runId)
            VirtualDisplayController.snapshotForRun(runId) ?: VirtualDisplaySnapshot.Inactive
        } else VirtualDisplaySnapshot.Inactive
        val vdVisible = virtualDisplayState.value.visible
        if (!vdVisible) userCollapsedSessionId = null
        // 虚拟屏激活时默认以小悬浮框呈现，除非用户主动收起了当前会话。
        capsuleExpanded.value = vdVisible && virtualDisplayState.value.sessionId != userCollapsedSessionId
        capsuleSupplementFocusable.value = false
        overlayHost.setActive(OverlaySurface.VIRTUAL_DISPLAY_BAR, vdVisible)
        overlayHost.setForegroundOverride(OverlaySurface.VIRTUAL_DISPLAY_BAR, vdVisible)
    }

    fun onVirtualDisplaySnapshot(snapshot: VirtualDisplaySnapshot, displayedRunId: String?): Boolean {
        val previous = virtualDisplayState.value
        val selected = displayedRunId?.let(VirtualDisplayController::snapshotForRun)
            ?: snapshot.takeIf { displayedRunId == null } ?: VirtualDisplaySnapshot.Inactive
        virtualDisplayState.value = selected
        callbacks.onVirtualDisplayUpdated(selected)
        overlayHost.setActive(OverlaySurface.VIRTUAL_DISPLAY_BAR, selected.visible)
        overlayHost.setForegroundOverride(OverlaySurface.VIRTUAL_DISPLAY_BAR, selected.visible)
        check(!OverlaySurface.VIRTUAL_DISPLAY_BAR.supportsVoice) { "VIRTUAL_DISPLAY_BAR must remain strictly voice-free" }
        if (!selected.visible) {
            userCollapsedSessionId = null
            if (fullVirtualPreview.value) setFullVirtualPreview(false)
            if (previous.visible) {
                capsuleExpanded.value = false
                updateCapsuleWindowBounds(expanding = false)
                return true
            }
            return false
        }
        val shouldAutoOpenMiniBox =
            !fullVirtualPreview.value &&
                !capsuleSupplementFocusable.value &&
                !capsuleExpanded.value &&
                (selected.needsIntervention || selected.sessionId != userCollapsedSessionId)
        if (shouldAutoOpenMiniBox) {
            if (selected.needsIntervention) userCollapsedSessionId = null
            capsuleExpanded.value = true
            updateCapsuleWindowBounds(expanding = true)
            return true
        }
        if (previous.visible != selected.visible) {
            updateCapsuleWindowBounds()
            return true
        }
        val layoutMetricsChanged =
            selected.width != previous.width ||
                selected.height != previous.height ||
                selected.needsIntervention != previous.needsIntervention ||
                (selected.stepSummary.isNotBlank() != previous.stepSummary.isNotBlank())
        if (layoutMetricsChanged) {
            updateCapsuleWindowBounds()
        }
        return false
    }

    fun clearPendingVirtualTakeoverIfOwnerChanged(ownerRunId: String?) = vdActions.clearPendingTakeoverIfOwnerChanged(ownerRunId)

    fun setAllowInForeground(allow: Boolean) {
        overlayHost.setForegroundOverride(OverlaySurface.RUNNING_CAPSULE, allow)
        overlayHost.setForegroundOverride(OverlaySurface.VIRTUAL_DISPLAY_BAR, allow || virtualDisplayState.value.visible)
    }

    fun showOverlay(allowInForeground: Boolean = false) {
        if (destroyed) return
        overlayDesired = true
        if (allowInForeground || virtualDisplayState.value.visible) setAllowInForeground(true)
        if (!overlayHost.isSuppressed(OverlaySurface.RUNNING_CAPSULE)) attachAmbientWindows()
    }

    fun removeAmbientWindows() { overlayDesired = false; detachAmbientWindows() }

    fun removeOverlayWindows() {
        overlayDesired = false; detachAmbientWindows(); unregisterResultCardBack()
        resultCardView?.let { runCatching { windowManager?.removeView(it) } }
        resultCardView = null; windowManager = null
    }

    fun setCapsuleYielded(yielded: Boolean) { applyCapsuleYielded(yielded); overlayHost.setYielded(OverlaySurface.RUNNING_CAPSULE, yielded) }

    fun setKeepScreenOn(enabled: Boolean) { keepScreenOn = enabled; capsuleView?.keepScreenOn = enabled; callbacks.onKeepScreenOnChanged(enabled) }

    fun setCapsuleInputMode(focusable: Boolean) { capsuleSupplementFocusable.value = focusable; updateCapsuleWindowBounds(); applyCapsuleFocus() }

    fun enterFinalState(finalState: AgentOverlayState, runId: String?, handoff: AgentRuntimeWire.EntryHandoff?, shouldShowResultCard: Boolean) {
        state.value = finalState
        if (!shouldShowResultCard) { callbacks.onDismissResult(runId); return }
        capsuleExpanded.value = false; removeAmbientWindows()
        if (windowManager == null && (AgentAccessibilityService.current() != null || Settings.canDrawOverlays(context))) {
            windowManager = overlayContext().getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        }
        windowManager?.let { showResultCard(it, runId, handoff) } ?: callbacks.onDismissResult(runId)
    }

    fun resumeVirtualDisplay(runId: String?, snapshot: VirtualDisplaySnapshot) = vdActions.resumeAuto(runId, snapshot)
    fun onConfigurationChanged() = updateCapsuleWindowBounds()

    fun destroy() {
        if (destroyed) return
        destroyed = true; setKeepScreenOn(false); vdActions.cancel()
        AgentOverlayClearance.detach(clearanceHost)
        overlayHost.unregister(OverlaySurface.RUNNING_CAPSULE, ownerId)
        overlayHost.unregister(OverlaySurface.VIRTUAL_DISPLAY_BAR, ownerId)
        removeOverlayWindows()
    }

    private fun syncSuppressedState() {
        if (destroyed) return
        if (overlayHost.isSuppressed(OverlaySurface.RUNNING_CAPSULE)) detachAmbientWindows()
        else if (overlayDesired) attachAmbientWindows()
    }

    private fun attachAmbientWindows() {
        if (destroyed || capsuleView != null) return
        val factory = RuntimeOverlayViewFactory.installed ?: return onControlWindowUnavailable()
        if (AgentAccessibilityService.current() == null && !Settings.canDrawOverlays(context)) {
            return onControlWindowUnavailable()
        }
        val wm = overlayContext().getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return onControlWindowUnavailable()
        windowManager = wm
        val stage = runtimeOverlayStage(overlayContext(), owner)
        val glow = factory.createGlow(overlayContext(), owner) {
            RuntimeOverlayViewFactory.Glow(state.value, screenCornerRadii(), virtualDisplayState.value)
        }
        stage.addView(glow, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        val capsule = factory.createCapsule(overlayContext(), owner, capsuleBindings()).apply {
            isFocusableInTouchMode = true
            keepScreenOn = this@RuntimeCapsuleOverlayController.keepScreenOn
            setOnKeyListener { _, code, event ->
                if (code == KeyEvent.KEYCODE_BACK && fullVirtualPreview.value) {
                    if (event.action == KeyEvent.ACTION_UP) setFullVirtualPreview(false)
                    true
                } else false
            }
        }
        val capsuleLp = capsuleLayoutParams()
        val stageLp = glowLayoutParams().apply { softInputMode = LayoutParams.SOFT_INPUT_ADJUST_NOTHING }
        runCatching { wm.addView(stage, stageLp) }.onFailure { t ->
            AndroidAgentLogger.warnThrottled("runtime_glow_add_view_failed") { "Agent runtime stage addView failed: type=${t.safeLogType()}" }
            return onControlWindowUnavailable()
        }
        runCatching { wm.addView(capsule, capsuleLp) }.onFailure { t ->
            AndroidAgentLogger.warnThrottled("runtime_capsule_add_view_failed") { "Agent runtime capsule addView failed: type=${t.safeLogType()}" }
            runCatching { wm.removeView(stage) }
            return onControlWindowUnavailable()
        }
        stageView = stage
        capsuleView = capsule; capsuleParams = capsuleLp
        applyCapsuleYielded(capsuleYielded.value)
        applyCapsuleFocus()
        overlayHost.setActive(OverlaySurface.RUNNING_CAPSULE, true)
    }

    private fun onControlWindowUnavailable() {
        val snapshot = virtualDisplayState.value
        val runId = callbacks.shownRunId() ?: return
        if (state.value.phase != AgentOverlayPhase.RUNNING || snapshot.lifecycle == VirtualDisplayLifecycle.FAILED) return
        if (!snapshot.visible || snapshot.ownerRunId != runId || snapshot.userControlling) return
        if (guiControl.state.value.userPaused) return
        if (guiControl.pauseForUser(runId)) {
            RuntimeThemeHost.notifyOverlay(context.getString(R.string.vd_overlay_paused))
        } else {
            // The GUI lease may still be pending. Never stop a different run or a saved preview.
            callbacks.onStop(runId)
            RuntimeThemeHost.notifyOverlay(context.getString(R.string.vd_overlay_stop_requested))
        }
    }

    private fun detachAmbientWindows() {
        fullVirtualPreview.value = false
        removePreviewBack()
        mainHandler.removeCallbacks(restoreCapsule)
        capsuleYielded.value = false
        capsuleView?.keepScreenOn = false
        capsuleView?.let { runCatching { windowManager?.removeView(it) } }
        stageView?.let { runCatching { windowManager?.removeView(it) } }
        stageView = null
        capsuleView = null; capsuleParams = null
        overlayHost.setActive(OverlaySurface.RUNNING_CAPSULE, false)
        overlayHost.setYielded(OverlaySurface.RUNNING_CAPSULE, false)
    }

    private fun capsuleBindings() = RuntimeOverlayViewFactory.CapsuleBindings(
        guiState = guiControl.state, shownRunId = callbacks::shownRunId,
        virtualDisplay = { virtualDisplayState.value }, previewSource = VirtualDisplayController::previewSource,
        displaySessions = VirtualDisplayController::snapshotsForRun, pendingTakeoverRunId = { vdActions.pendingTakeoverRunId.value },
        fullPreview = { fullVirtualPreview.value },
        compactState = { RuntimeOverlayViewFactory.CompactState(state.value, capsuleExpanded.value, capsuleYielded.value) },
        onToggleExpanded = ::toggleCapsule,
        onCollapsedSettled = { if (!capsuleExpanded.value) updateCapsuleWindowBounds(expanding = false) },
        onPause = callbacks::onPause,
        onResumeFullPreview = { canPause, snap -> if (canPause && !snap.userControlling && !hasActiveVirtualOperation) callbacks.onResume() },
        onResumeCapsule = { runId, snap ->
            if (snap.userControlling) resumeVirtualDisplay(runId, snap) else if (!hasActiveVirtualOperation) callbacks.onResume()
        },
        onStop = callbacks::onStop, onSupplementModeChange = ::setCapsuleInputMode, onSupplement = callbacks::onSupplement,
        onSelectSession = vdActions::chooseSession, onTakeOver = vdActions::takeOver, onResumeAuto = vdActions::resumeAuto,
        onPreview = ::setFullVirtualPreview, onMove = vdActions::moveToMainDisplay, onRetry = vdActions::retry,
        onGesture = vdActions::dispatchGesture,
        onReturnToBackground = vdActions::returnToBackground,
        onCompleteIntervention = { runId, snap -> vdActions.completeIntervention(runId, snap, returnToBackground = true) },
        onDragBy = ::dragCapsuleBy,
        onDragEnd = ::finishCapsuleDrag,
    )

    private fun applyCapsuleYielded(yielded: Boolean) {
        if (!yielded) mainHandler.removeCallbacks(restoreCapsule)
        capsuleYielded.value = yielded
        // Avoid combining two obscuring application overlays over the same touch target.
        capsuleView?.visibility = if (yielded) android.view.View.INVISIBLE else android.view.View.VISIBLE
        updateCapsuleLayout("runtime_capsule_clearance_failed", "clearance") { lp ->
            val next = if (yielded) lp.flags or LayoutParams.FLAG_NOT_TOUCHABLE else lp.flags and LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            (lp.flags != next).also { if (it) lp.flags = next }
        }
    }

    private fun applyCapsuleFocus() {
        val wm = windowManager ?: return
        val capsule = capsuleView ?: return
        val lp = capsuleParams ?: return
        val next = if (capsuleSupplementFocusable.value || fullVirtualPreview.value) lp.flags and LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        else lp.flags or LayoutParams.FLAG_NOT_FOCUSABLE
        if (lp.flags == next) return
        lp.flags = next
        runCatching { wm.updateViewLayout(capsule, lp) }.onFailure { t ->
            AndroidAgentLogger.warnThrottled("runtime_capsule_focus_update_failed") { "Agent runtime capsule focus update failed: type=${t.safeLogType()}" }
        }
    }

    private fun toggleCapsule() {
        val expand = !capsuleExpanded.value
        val vd = virtualDisplayState.value
        if (vd.visible) {
            userCollapsedSessionId = if (expand) null else vd.sessionId
        }
        if (expand) updateCapsuleWindowBounds(expanding = true)
        capsuleExpanded.value = expand
        // 虚拟屏小悬浮框收起时会直接卸载画布视图，立即收缩窗口避免透明区域拦截触摸。
        if (!expand && vd.visible) updateCapsuleWindowBounds(expanding = false)
    }

    private fun dragCapsuleBy(dxPx: Float, dyPx: Float) {
        if (fullVirtualPreview.value && virtualDisplayState.value.visible) return
        val lp = capsuleParams ?: return
        dragCarryX += dxPx
        dragCarryY += dyPx
        val stepX = dragCarryX.toInt()
        val stepY = dragCarryY.toInt()
        if (stepX == 0 && stepY == 0) return
        dragCarryX -= stepX
        dragCarryY -= stepY
        val (clampedX, clampedY) = clampCapsulePosition(
            desiredX = (capsuleOffsetX + stepX),
            desiredY = ((capsuleOffsetY ?: statusBarHeightPx()) + stepY),
            windowWidthPx = lp.width,
            windowHeightPx = lp.height,
        )
        capsuleOffsetX = clampedX
        capsuleOffsetY = clampedY
        updateCapsuleLayout("runtime_capsule_drag_failed", "drag") { params ->
            (params.x != clampedX || params.y != clampedY).also { changed ->
                if (changed) {
                    params.x = clampedX
                    params.y = clampedY
                }
            }
        }
    }

    private fun finishCapsuleDrag() {
        dragCarryX = 0f
        dragCarryY = 0f
        val lp = capsuleParams ?: return
        if (!fullVirtualPreview.value || !virtualDisplayState.value.visible) {
            val metrics = windowManager?.currentWindowMetrics
            val insets = metrics?.windowInsets?.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val screenW = metrics?.bounds?.width() ?: context.resources.displayMetrics.widthPixels
            val sideInset = maxOf(insets?.left ?: 0, insets?.right ?: 0)
            val usableW = (screenW - sideInset * 2).coerceAtLeast(lp.width)
            val maxOffsetX = ((usableW - lp.width) / 2).coerceAtLeast(0)
            val snapMarginPx = dpToPx(CAPSULE_EDGE_SNAP_MARGIN_DP)
            val edgeInsetPx = dpToPx(CAPSULE_EDGE_INSET_DP).coerceAtMost(maxOffsetX)
            val dockedX = when {
                maxOffsetX <= edgeInsetPx -> capsuleOffsetX
                capsuleOffsetX <= -(maxOffsetX - snapMarginPx) -> -(maxOffsetX - edgeInsetPx)
                capsuleOffsetX >= (maxOffsetX - snapMarginPx) -> (maxOffsetX - edgeInsetPx)
                else -> capsuleOffsetX
            }
            if (dockedX != capsuleOffsetX) {
                capsuleOffsetX = dockedX
                updateCapsuleLayout("runtime_capsule_snap_failed", "snap") { params ->
                    (params.x != dockedX).also { changed -> if (changed) params.x = dockedX }
                }
            }
            saveCurrentPosition()
        }
    }

    private fun restoreSavedPosition() {
        runCatching {
            if (overlayPrefs.getBoolean(PREF_HAS_POSITION, false)) {
                capsuleOffsetX = overlayPrefs.getInt(PREF_OFFSET_X, 0)
                val savedY = overlayPrefs.getInt(PREF_OFFSET_Y, -1)
                capsuleOffsetY = savedY.takeIf { it >= 0 }
            }
        }
    }

    private fun saveCurrentPosition() {
        runCatching {
            overlayPrefs.edit()
                .putBoolean(PREF_HAS_POSITION, true)
                .putInt(PREF_OFFSET_X, capsuleOffsetX)
                .putInt(PREF_OFFSET_Y, capsuleOffsetY ?: -1)
                .apply()
        }
    }

    private fun clampCapsulePosition(desiredX: Int, desiredY: Int, windowWidthPx: Int, windowHeightPx: Int): Pair<Int, Int> {
        val metrics = windowManager?.currentWindowMetrics
        val insets = metrics?.windowInsets?.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val screenW = metrics?.bounds?.width() ?: context.resources.displayMetrics.widthPixels
        val screenH = metrics?.bounds?.height() ?: context.resources.displayMetrics.heightPixels
        val sideInset = maxOf(insets?.left ?: 0, insets?.right ?: 0)
        val usableW = (screenW - sideInset * 2).coerceAtLeast(windowWidthPx)
        val maxOffsetX = ((usableW - windowWidthPx) / 2).coerceAtLeast(0)
        val minY = statusBarHeightPx()
        val bottomInset = insets?.bottom ?: 0
        val maxY = (screenH - bottomInset - windowHeightPx).coerceAtLeast(minY)
        return desiredX.coerceIn(-maxOffsetX, maxOffsetX) to desiredY.coerceIn(minY, maxY)
    }

    private fun computeCapsuleBoundsPx(expanding: Boolean): Pair<Int, Int> {
        val snapshot = virtualDisplayState.value
        val vdVisible = snapshot.visible
        val focusable = capsuleSupplementFocusable.value
        val metrics = windowManager?.currentWindowMetrics
        val density = context.resources.displayMetrics.density
        val insets = metrics?.windowInsets?.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val sideInset = maxOf(insets?.left ?: 0, insets?.right ?: 0)
        val screenWidth = metrics?.bounds?.width() ?: context.resources.displayMetrics.widthPixels
        val usableW = ((screenWidth - sideInset * 2) / density).toInt().coerceAtLeast(1)
        val usableH = (((metrics?.bounds?.height() ?: context.resources.displayMetrics.heightPixels) - statusBarHeightPx() - (insets?.bottom ?: 0)) / density).toInt().coerceAtLeast(1)
        val full = fullVirtualPreview.value && vdVisible
        if (full) {
            return (metrics?.bounds?.width() ?: context.resources.displayMetrics.widthPixels) to
                (metrics?.bounds?.height() ?: context.resources.displayMetrics.heightPixels)
        }
        val ratio = snapshot.aspectRatio
        val stage = vdVisible && (full || expanding && !focusable)
        val widthDp = when {
            focusable && vdVisible && !full -> CAPSULE_MICRO_WINDOW_WIDTH_DP
            stage -> EAR_TAB_DP + if (ratio > 1f) CAPSULE_LANDSCAPE_STAGE_WIDTH_DP else CAPSULE_PORTRAIT_STAGE_WIDTH_DP
            vdVisible -> CAPSULE_MICRO_WINDOW_WIDTH_DP
            else -> CAPSULE_WINDOW_WIDTH_DP
        }.coerceAtMost(usableW)
        val heightDp = when {
            focusable -> CAPSULE_SUPPLEMENT_HEIGHT_DP
            stage -> (((widthDp - EAR_TAB_DP).coerceAtLeast(1) / ratio).toInt()).coerceIn(1, CAPSULE_STAGE_HEIGHT_DP)
            expanding -> CAPSULE_CONTROLS_HEIGHT_DP
            else -> CAPSULE_COLLAPSED_HEIGHT_DP
        }.coerceAtMost(usableH)
        return dpToPx(widthDp) to dpToPx(heightDp)
    }

    private fun updateCapsuleWindowBounds(expanding: Boolean = capsuleExpanded.value) {
        val snapshot = virtualDisplayState.value
        val full = fullVirtualPreview.value && snapshot.visible
        val (width, height) = computeCapsuleBoundsPx(expanding)
        val defaultY = statusBarHeightPx() + dpToPx(if (snapshot.visible && expanding) 8 else 0)
        val (targetX, targetY) = if (full) {
            0 to 0
        } else {
            clampCapsulePosition(
                desiredX = capsuleOffsetX,
                desiredY = capsuleOffsetY ?: defaultY,
                windowWidthPx = width,
                windowHeightPx = height,
            ).also { (cx, cy) ->
                capsuleOffsetX = cx
                if (capsuleOffsetY != null) capsuleOffsetY = cy
            }
        }
        updateCapsuleLayout("runtime_capsule_resize_failed", "resize") { lp ->
            (lp.width != width || lp.height != height || lp.x != targetX || lp.y != targetY).also {
                if (it) { lp.x = targetX; lp.y = targetY; lp.width = width; lp.height = height }
            }
        }
    }

    private fun updateCapsuleLayout(logKey: String, action: String, mutate: (LayoutParams) -> Boolean) {
        val wm = windowManager ?: return; val capsule = capsuleView ?: return; val lp = capsuleParams ?: return
        if (!mutate(lp)) return
        runCatching { wm.updateViewLayout(capsule, lp) }.onFailure { t ->
            AndroidAgentLogger.warnThrottled(logKey) { "Agent runtime capsule $action failed: type=${t.safeLogType()}" }
        }
    }

    private fun setFullVirtualPreview(open: Boolean) {
        val snapshot = virtualDisplayState.value
        if (open && !snapshot.visible) return
        fullVirtualPreview.value = open
        if (open) {
            vdActions.expandPreview(snapshot, manualTakeover = snapshot.userControlling)
        } else if (snapshot.expandedForUser && !snapshot.needsIntervention) {
            snapshot.lease?.let { lease ->
                VirtualDisplayController.returnToBackground(lease = lease)
            }
        }
        updateCapsuleWindowBounds(); applyCapsuleFocus(); removePreviewBack()
        if (open) capsuleView?.requestFocus()
        if (open && Build.VERSION.SDK_INT >= 33) {
            val view = capsuleView ?: return
            val dispatcher = view.findOnBackInvokedDispatcher() ?: run { view.requestFocus(); return }
            val callback = OnBackInvokedCallback { setFullVirtualPreview(false) }
            runCatching { dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback) }
                .onSuccess { previewBack = dispatcher to callback }
        }
    }

    private fun showResultCard(wm: WindowManager, runId: String?, handoff: AgentRuntimeWire.EntryHandoff?) {
        if (resultCardView != null) return
        val factory = RuntimeOverlayViewFactory.installed ?: run { callbacks.onDismissResult(runId); return }
        val card = factory.createResultCard(overlayContext(), owner) {
            RuntimeOverlayViewFactory.ResultCard(
                state = state.value,
                hasVirtualDisplayApp = virtualDisplayState.value.active && virtualDisplayState.value.packageName.isNotBlank(),
                onClose = { callbacks.onDismissResult(runId) },
                onOpenNexo = { openNexoFromResult(runId, handoff) },
                onOpenVirtualApp = { vdActions.openFromResult(runId, virtualDisplayState.value) },
            )
        }
        runCatching { wm.addView(card, resultCardLayoutParams()) }.onFailure { t ->
            AndroidAgentLogger.warnThrottled("runtime_result_card_add_view_failed") { "Agent runtime result card addView failed: type=${t.safeLogType()}" }
            return
        }
        resultCardView = card; registerResultCardBack(card, runId); card.requestFocus()
    }

    private fun openNexoFromResult(runId: String?, handoff: AgentRuntimeWire.EntryHandoff?) {
        val conversationId = handoff?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
            ?.let { AgentUiHandoffPayload.from(it.payload).conversationId }?.takeIf(String::isNotBlank)
        val archive = handoff?.takeIf { it.source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
            ?.let { item -> AgentExternalArchivePayload.from(item.payload)?.conversationKey?.let { item.source to it } }
        val intent = NexoUiContract.launchIntent(context)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).apply {
                if (conversationId != null) {
                    action = NexoUiContract.ACTION_OPEN_CONVERSATION_ID; putExtra(NexoUiContract.EXTRA_CONVERSATION_ID, conversationId)
                } else if (archive != null) {
                    action = NexoUiContract.ACTION_OPEN_ARCHIVED_CONVERSATION
                    putExtra(NexoUiContract.EXTRA_HANDOFF_SOURCE, archive.first); putExtra(NexoUiContract.EXTRA_CONVERSATION_KEY, archive.second)
                }
            }
        val options = ActivityOptions.makeBasic().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                pendingIntentBackgroundActivityStartMode = if (Build.VERSION.SDK_INT >= 36) ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE
                else ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
            }
        }
        val launched = runCatching {
            PendingIntent.getActivity(context, RESULT_OPEN_REQUEST_CODE, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                .send(context, 0, null, null, null, null, options.toBundle())
        }
        if (launched.isFailure) { AndroidAgentLogger.warn("Agent runtime result open failed: type=${launched.exceptionOrNull()?.safeLogType()}"); return }
        callbacks.onDismissResult(runId)
    }

    private fun registerResultCardBack(view: View, runId: String?) {
        unregisterResultCardBack()
        val dispatcher = view.findOnBackInvokedDispatcher() ?: run { AndroidAgentLogger.warn("Agent runtime result card back dispatcher unavailable"); return }
        val callback = OnBackInvokedCallback { callbacks.onDismissResult(runId) }
        dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback)
        resultCardBack = dispatcher to callback
    }

    private fun unregisterResultCardBack() { resultCardBack?.let { (d, c) -> resultCardBack = null; runCatching { d.unregisterOnBackInvokedCallback(c) } } }
    private fun removePreviewBack() { previewBack?.let { (d, c) -> previewBack = null; runCatching { d.unregisterOnBackInvokedCallback(c) } } }

    private fun capsuleLayoutParams(): LayoutParams {
        val (width, height) = computeCapsuleBoundsPx(expanding = capsuleExpanded.value)
        val defaultY = statusBarHeightPx() + dpToPx(if (virtualDisplayState.value.visible && capsuleExpanded.value) 8 else 0)
        val (initX, initY) = clampCapsulePosition(
            desiredX = capsuleOffsetX,
            desiredY = capsuleOffsetY ?: defaultY,
            windowWidthPx = width,
            windowHeightPx = height,
        )
        return LayoutParams(
            width,
            height,
            overlayType(),
            LayoutParams.FLAG_HARDWARE_ACCELERATED or LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCH_MODAL or LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = initX
            y = initY
            windowAnimations = 0
            alpha = 1f
            softInputMode = LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    private fun resultCardLayoutParams() = LayoutParams(
        LayoutParams.MATCH_PARENT, (context.resources.displayMetrics.heightPixels * RESULT_CARD_HEIGHT_RATIO).toInt(), overlayType(),
        LayoutParams.FLAG_HARDWARE_ACCELERATED or LayoutParams.FLAG_NOT_TOUCH_MODAL or LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; softInputMode = LayoutParams.SOFT_INPUT_ADJUST_PAN }

    @Suppress("DEPRECATION")
    private fun glowLayoutParams(): LayoutParams {
        return LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, overlayType(),
            LayoutParams.FLAG_HARDWARE_ACCELERATED or LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCHABLE or LayoutParams.FLAG_LAYOUT_IN_SCREEN or LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            flags = flags or LayoutParams.FLAG_NOT_TOUCH_MODAL
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            if (type == LayoutParams.TYPE_APPLICATION_OVERLAY) {
                alpha = context.getSystemService(android.hardware.input.InputManager::class.java)
                    .maximumObscuringOpacityForTouch
            }
        }
    }

    private fun screenCornerRadii(): ScreenCornerRadii {
        val display = (overlayContext().getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(Display.DEFAULT_DISPLAY)
        val fallback = dpToPx(FALLBACK_SCREEN_CORNER_DP).toFloat()
        fun r(pos: Int) = safeScreenCornerRadius(fallback) { display?.getRoundedCorner(pos)?.radius }
        return ScreenCornerRadii(r(RoundedCorner.POSITION_TOP_LEFT), r(RoundedCorner.POSITION_TOP_RIGHT), r(RoundedCorner.POSITION_BOTTOM_RIGHT), r(RoundedCorner.POSITION_BOTTOM_LEFT))
    }

    private fun overlayType() = if (AgentAccessibilityService.current() != null) LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else LayoutParams.TYPE_APPLICATION_OVERLAY
    private fun overlayContext(): Context = AgentAccessibilityService.current() ?: context
    private fun statusBarHeightPx(): Int {
        val metrics = (overlayContext().getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.currentWindowMetrics ?: return dpToPx(28)
        return metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top.takeIf { it > 0 } ?: dpToPx(28)
    }
    private fun dpToPx(dp: Int): Int = (dp * context.resources.displayMetrics.density).toInt()
    private fun runOnMain(block: () -> Unit) { if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block) }

    private companion object {
        const val RESULT_CARD_HEIGHT_RATIO = 0.5f; const val RESULT_OPEN_REQUEST_CODE = 1108
        const val EAR_TAB_DP = 34
        const val CAPSULE_WINDOW_WIDTH_DP = 296; const val CAPSULE_MICRO_WINDOW_WIDTH_DP = 312
        const val CAPSULE_PORTRAIT_STAGE_WIDTH_DP = 264; const val CAPSULE_LANDSCAPE_STAGE_WIDTH_DP = 468
        const val CAPSULE_COLLAPSED_HEIGHT_DP = 88; const val CAPSULE_CONTROLS_HEIGHT_DP = 148
        const val CAPSULE_STAGE_HEIGHT_DP = 560; const val CAPSULE_SUPPLEMENT_HEIGHT_DP = 268
        const val CAPSULE_CLEARANCE_SLOP_DP = 8; const val FALLBACK_SCREEN_CORNER_DP = 28
        const val CAPSULE_EDGE_SNAP_MARGIN_DP = 26; const val CAPSULE_EDGE_INSET_DP = 8
        const val OVERLAY_PREFS_NAME = "nexo_runtime_capsule_prefs"
        const val PREF_HAS_POSITION = "has_position"
        const val PREF_OFFSET_X = "offset_x"
        const val PREF_OFFSET_Y = "offset_y"
    }
}
