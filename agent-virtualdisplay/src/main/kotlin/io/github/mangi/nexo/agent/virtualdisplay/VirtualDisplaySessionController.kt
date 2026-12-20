package io.github.mangi.nexo.agent.virtualdisplay

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.Display
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayEvent
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayInterventionReason
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayState
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayTransitionRecord
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** Owns one virtual-display resource bundle, its explicit 6-state machine, and its session lease. */
class VirtualDisplaySessionController(
    val registryKey: String = UUID.randomUUID().toString(),
    onPauseGuiControl: (String) -> Boolean = VirtualDisplayController::pauseGuiControlForRun,
    onResumeGuiControl: (String) -> Unit = VirtualDisplayController::resumeGuiControlForRun,
) {
    private val lock = ReentrantLock()
    @Volatile private var disposed = false

    // Preserved field names for VirtualDisplaySessionTest & VirtualDisplaySessionRegistryTest reflection seams.
    private val mutableSnapshots = MutableStateFlow(VirtualDisplaySnapshot.Inactive)
    val snapshots: StateFlow<VirtualDisplaySnapshot> = mutableSnapshots.asStateFlow()
    private var latestFullBitmap: Bitmap? = null
    private val healthScheduleGeneration = AtomicLong(0L)
    private var unownedSinceElapsedMs: Long = 0L

    private val manualGeneration = AtomicLong(0L)
    private val sessionSequence = AtomicLong(0L)
    private val releaseGeneration = AtomicLong(0L)

    private var activeDisplayId: Int = Display.DEFAULT_DISPLAY
    private var displayWidth: Int = 1080
    private var displayHeight: Int = 2400
    private var displayDensityDpi: Int = 420
    private var controllerContext: Context? = null
    @Volatile private var rootAvailability: () -> Boolean = { RootAccess.isGranted }
    private var currentSessionId: String = ""

    private val audioFocus = VirtualDisplayAudioFocusManager(lock)
    private val transport = VirtualDisplayBackendTransport()
    private val modeManager = VirtualDisplaySessionModeManager(
        lock = lock,
        snapshots = mutableSnapshots,
        manualGeneration = manualGeneration,
        ownedByCallerLocked = ::ownedByCallerLocked,
        onPauseGuiControl = onPauseGuiControl,
        onResumeGuiControl = onResumeGuiControl,
    )
    private val framePipeline = VirtualDisplayFramePipeline(
        lock = lock,
        getLatestBitmap = { latestFullBitmap },
        setLatestBitmap = { latestFullBitmap = it },
        isActiveDisplayId = { CanvasRoutingPolicy.isVirtualDisplay(activeDisplayId) },
        onFrameDecodedLocked = { now ->
            val current = mutableSnapshots.value
            if (current.active) {
                mutableSnapshots.value = current.copy(
                    lastFrameAtElapsedMs = now.coerceAtLeast(1),
                    failureReason = current.failureReason.takeUnless { it == "NO_FIRST_FRAME" },
                )
            }
        },
    )
    private val inputDispatcher = VirtualDisplayInputDispatcher(
        lock = lock,
        snapshots = mutableSnapshots,
        isVirtualDisplayEnabled = ::virtualDisplayEnabled,
        contextProvider = { controllerContext },
    )
    private val launchHealth = VirtualDisplayLaunchAndHealth(
        lock = lock,
        snapshots = mutableSnapshots,
        healthScheduleGeneration = healthScheduleGeneration,
        isDisplayHealthyLocked = ::isCurrentDisplayHealthyLocked,
        contextProvider = { controllerContext },
    )
    private val lifecycleOps = VirtualDisplaySessionLifecycle(
        host = object : VirtualDisplaySessionLifecycle.Host {
            override val registryKey: String get() = this@VirtualDisplaySessionController.registryKey
            override var disposed: Boolean
                get() = this@VirtualDisplaySessionController.disposed
                set(value) { this@VirtualDisplaySessionController.disposed = value }
            override var activeDisplayId: Int
                get() = this@VirtualDisplaySessionController.activeDisplayId
                set(value) { this@VirtualDisplaySessionController.activeDisplayId = value }
            override var displayWidth: Int
                get() = this@VirtualDisplaySessionController.displayWidth
                set(value) { this@VirtualDisplaySessionController.displayWidth = value }
            override var displayHeight: Int
                get() = this@VirtualDisplaySessionController.displayHeight
                set(value) { this@VirtualDisplaySessionController.displayHeight = value }
            override var displayDensityDpi: Int
                get() = this@VirtualDisplaySessionController.displayDensityDpi
                set(value) { this@VirtualDisplaySessionController.displayDensityDpi = value }
            override var currentSessionId: String
                get() = this@VirtualDisplaySessionController.currentSessionId
                set(value) { this@VirtualDisplaySessionController.currentSessionId = value }
            override var controllerContext: Context?
                get() = this@VirtualDisplaySessionController.controllerContext
                set(value) { this@VirtualDisplaySessionController.controllerContext = value }
            override var rootAvailability: () -> Boolean
                get() = this@VirtualDisplaySessionController.rootAvailability
                set(value) { this@VirtualDisplaySessionController.rootAvailability = value }
            override fun latestFullBitmap(): Bitmap? = latestFullBitmap
            override fun validate(lease: VirtualDisplayLease?): Boolean = this@VirtualDisplaySessionController.validate(lease)
            override fun ownedByCallerLocked(lease: VirtualDisplayLease?, ownerRunId: String): Boolean =
                this@VirtualDisplaySessionController.ownedByCallerLocked(lease, ownerRunId)
            override fun claimRunOwnership(runId: String): Boolean = this@VirtualDisplaySessionController.claimRunOwnership(runId)
            override fun dispatchIfSessionCurrent(expected: VirtualDisplaySnapshot, dispatch: () -> Unit): Boolean =
                this@VirtualDisplaySessionController.dispatchIfSessionCurrent(expected, dispatch)
            override fun reservationStamp(): Pair<Long, Long> = this@VirtualDisplaySessionController.reservationStamp()
            override fun <T> withRunReservation(ownerRunId: String, expected: Pair<Long, Long>, action: () -> T): T? =
                this@VirtualDisplaySessionController.withRunReservation(ownerRunId, expected, action)
            override fun isCurrentDisplayHealthyLocked(context: Context): Boolean =
                this@VirtualDisplaySessionController.isCurrentDisplayHealthyLocked(context)
            override fun releaseResourcesLocked(context: Context?, rootAvailable: () -> Boolean, restoreAudio: Boolean) =
                this@VirtualDisplaySessionController.releaseResourcesLocked(context, rootAvailable, restoreAudio)
            override fun release(context: Context?, rootAvailable: () -> Boolean, ownerRunId: String, lease: VirtualDisplayLease?) =
                this@VirtualDisplaySessionController.release(context, rootAvailable, ownerRunId, lease)
        },
        lock = lock,
        snapshots = mutableSnapshots,
        modeManager = modeManager,
        framePipeline = framePipeline,
        transport = transport,
        audioFocus = audioFocus,
        launchHealth = launchHealth,
        manualGeneration = manualGeneration,
        sessionSequence = sessionSequence,
        releaseGeneration = releaseGeneration,
        healthScheduleGeneration = healthScheduleGeneration,
    )

    val preview: StateFlow<Bitmap?> = framePipeline.preview
    val previewSource: VirtualDisplayPreviewSource = framePipeline.previewSource
    val machineState: StateFlow<VirtualDisplayState> = modeManager.machineState

    fun isBackendAvailable(rootAvailable: Boolean, lsposedAvailable: Boolean): Boolean = rootAvailable || lsposedAvailable
    fun stateHistory(): List<VirtualDisplayTransitionRecord> = modeManager.history()
    fun currentLease(): VirtualDisplayLease? = lock.withLock { mutableSnapshots.value.lease }
    fun validate(lease: VirtualDisplayLease?): Boolean = lease != null && mutableSnapshots.value.lease == lease
    fun currentDisplayId(): Int = lock.withLock { activeDisplayId.takeIf { CanvasRoutingPolicy.isVirtualDisplay(it) } ?: Display.DEFAULT_DISPLAY }

    fun expandForUser(manualTakeover: Boolean = false, lease: VirtualDisplayLease? = null): Boolean =
        modeManager.expandForUser(manualTakeover, lease)

    fun returnToBackground(stepSummary: String? = null, lease: VirtualDisplayLease? = null): Boolean =
        modeManager.returnToBackground(stepSummary, lease)

    fun requestIntervention(
        reason: VirtualDisplayInterventionReason,
        prompt: String = "",
        handoffToMainSuggested: Boolean = false,
        lease: VirtualDisplayLease? = null,
        ownerRunId: String = "",
    ): Boolean = modeManager.requestIntervention(reason, prompt, handoffToMainSuggested, lease, ownerRunId)

    fun resolveIntervention(returnToBackground: Boolean = true, stepSummary: String? = null, lease: VirtualDisplayLease? = null): Boolean =
        modeManager.resolveIntervention(returnToBackground, stepSummary, lease)

    fun updateStepSummary(stepSummary: String, lease: VirtualDisplayLease? = null): Boolean =
        modeManager.updateStepSummary(stepSummary, lease)

    fun setUserControlling(controlling: Boolean, lease: VirtualDisplayLease? = null): Boolean =
        modeManager.setUserControlling(controlling, lease, ::validate)

    fun recordFocusObservation(
        lease: VirtualDisplayLease?,
        observation: VirtualDisplayFocusObservation,
        observedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
    ): Boolean = lock.withLock {
        val current = mutableSnapshots.value
        if (lease == null || current.lease != lease ||
            observation == VirtualDisplayFocusObservation.UNKNOWN || observedAtElapsedMs <= 0L
        ) return false
        mutableSnapshots.value = current.copy(focusObservation = observation, focusObservedAtElapsedMs = observedAtElapsedMs)
        true
    }

    fun dispatchIfSessionCurrent(expected: VirtualDisplaySnapshot, dispatch: () -> Unit): Boolean = lock.withLock {
        val current = mutableSnapshots.value
        if (!current.active || current.lifecycle != VirtualDisplayLifecycle.ACTIVE ||
            current.sessionId != expected.sessionId || current.displayId != expected.displayId ||
            current.ownerRunId != expected.ownerRunId || (expected.lease != null && current.lease != expected.lease)
        ) return false
        if (current.failureReason == "HANDOFF_UNCONFIRMED" || current.failureReason == "LAUNCH_UNCONFIRMED" ||
            (current.materializingToMain && !expected.materializingToMain)
        ) return false
        dispatch()
        true
    }

    fun dispatchIfManualTargetCurrent(target: VirtualDisplayGestureTarget, dispatch: () -> Unit): Boolean {
        if (!lock.tryLock()) return false
        try {
            if (!virtualDisplayEnabled() || !target.matches(mutableSnapshots.value)) return false
            dispatch()
            return true
        } finally { lock.unlock() }
    }

    fun leaseRejectionCode(lease: VirtualDisplayLease?): String = lock.withLock {
        val current = mutableSnapshots.value
        when {
            !virtualDisplayEnabled() -> "VIRTUAL_DISPLAY_DISABLED"
            lease == null || current.lease != lease -> "DISPLAY_LEASE_EXPIRED"
            current.needsIntervention -> "DISPLAY_NEEDS_INTERVENTION"
            current.userControlling -> "DISPLAY_USER_CONTROLLING"
            !current.canTryInput -> "DISPLAY_VIEW_ONLY"
            else -> "DISPLAY_LEASE_EXPIRED"
        }
    }

    fun canDispatchAgentInput(lease: VirtualDisplayLease?): Boolean = lock.withLock {
        val current = mutableSnapshots.value
        virtualDisplayEnabled() &&
            lease != null &&
            current.lease == lease &&
            current.canTryInput &&
            !current.userControlling &&
            !current.needsIntervention
    }

    fun injectTapRpc(lease: VirtualDisplayLease?, x: Int, y: Int): VirtualDisplayBridgeInput =
        transport.executeBridgeRpc({ dispatchIfLeaseCurrent(lease, it) }, "tap", JSONObject().put("x", x).put("y", y)).inputOutcome()
            .takeIf { it != VirtualDisplayBridgeInput.NOT_SENT }
            ?: transport.tryPrivilegedInput(controllerContext, lease, { dispatchIfLeaseCurrent(lease, it) }) { ops, id -> ops.injectTap(id, x, y) }

    fun injectLongPressRpc(lease: VirtualDisplayLease?, x: Int, y: Int, durationMs: Int): VirtualDisplayBridgeInput =
        transport.executeBridgeRpc({ dispatchIfLeaseCurrent(lease, it) }, "long_press", JSONObject().put("x", x).put("y", y).put("duration_ms", durationMs), durationMs + 2_500L).inputOutcome()
            .takeIf { it != VirtualDisplayBridgeInput.NOT_SENT }
            ?: transport.tryPrivilegedInput(controllerContext, lease, { dispatchIfLeaseCurrent(lease, it) }) { ops, id -> ops.injectLongPress(id, x, y, durationMs) }

    fun injectSwipeRpc(lease: VirtualDisplayLease?, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): VirtualDisplayBridgeInput =
        transport.executeBridgeRpc({ dispatchIfLeaseCurrent(lease, it) }, "swipe", JSONObject().put("x1", x1).put("y1", y1).put("x2", x2).put("y2", y2).put("duration_ms", durationMs), durationMs + 2_500L).inputOutcome()
            .takeIf { it != VirtualDisplayBridgeInput.NOT_SENT }
            ?: transport.tryPrivilegedInput(controllerContext, lease, { dispatchIfLeaseCurrent(lease, it) }) { ops, id -> ops.injectSwipe(id, x1, y1, x2, y2, durationMs) }

    fun injectKeyRpc(lease: VirtualDisplayLease?, keyCode: Int, meta: Int = 0): VirtualDisplayBridgeInput =
        transport.executeBridgeRpc({ dispatchIfLeaseCurrent(lease, it) }, "key", JSONObject().put("keycode", keyCode).put("meta", meta)).inputOutcome()
            .takeIf { it != VirtualDisplayBridgeInput.NOT_SENT }
            ?: transport.tryPrivilegedInput(controllerContext, lease, { dispatchIfLeaseCurrent(lease, it) }) { ops, id -> ops.injectKey(id, keyCode, meta) }

    fun injectPasteTextRpc(lease: VirtualDisplayLease?, text: String): VirtualDisplayBridgeInput =
        transport.executeBridgeRpc({ dispatchIfLeaseCurrent(lease, it) }, "paste_text", JSONObject().put("text", text), 4_000L).inputOutcome()
            .takeIf { it != VirtualDisplayBridgeInput.NOT_SENT }
            ?: transport.tryPrivilegedInput(controllerContext, lease, { dispatchIfLeaseCurrent(lease, it) }) { ops, id -> ops.injectText(id, text) }

    internal fun queryTopPackageRpc(lease: VirtualDisplayLease?): String? =
        transport.executeBridgeRpc({ dispatchIfLeaseCurrent(lease, it) }, "top_window")
            ?.body?.takeIf { it.optBoolean("ok") }?.optString("package_name")?.takeIf(String::isNotBlank)
            ?: lease?.displayId?.let { transport.tryPrivilegedTopPackage(controllerContext, it) }

    fun dispatchIfLeaseCurrent(lease: VirtualDisplayLease?, dispatch: () -> Unit): Boolean = lock.withLock {
        val current = mutableSnapshots.value
        if (!virtualDisplayEnabled() || lease == null || current.lease != lease || !current.canTryInput ||
            current.userControlling || current.needsIntervention
        ) return false
        dispatch()
        true
    }

    fun reservationStamp(): Pair<Long, Long> = lock.withLock { releaseGeneration.get() to mutableSnapshots.value.ownershipGeneration }

    fun <T> withRunReservation(ownerRunId: String, expected: Pair<Long, Long>, action: () -> T): T? = lock.withLock {
        if (disposed || reservationStamp() != expected || (ownerRunId.isNotBlank() && mutableSnapshots.value.ownerRunId != ownerRunId)) return null
        action()
    }

    private fun ownedByCallerLocked(lease: VirtualDisplayLease?, ownerRunId: String): Boolean {
        val current = mutableSnapshots.value
        if (lease != null) return current.lease == lease
        if (ownerRunId.isBlank()) return current.ownerRunId.isBlank()
        return current.ownerRunId.isBlank() || current.ownerRunId == ownerRunId
    }

    fun claimRunOwnership(runId: String): Boolean = lock.withLock {
        if (runId.isBlank() || disposed) return false
        val current = mutableSnapshots.value
        if (current.ownerRunId.isNotBlank() && current.ownerRunId != runId) return false
        if (current.ownerRunId.isBlank()) {
            mutableSnapshots.value = current.copy(ownerRunId = runId, previewOwnerRunId = "", ownershipGeneration = current.ownershipGeneration + 1L)
        }
        unownedSinceElapsedMs = 0L
        true
    }

    fun claimLease(ownerRunId: String): VirtualDisplayLease? = lock.withLock {
        if (ownerRunId.isBlank()) return null
        val current = mutableSnapshots.value
        if (!current.active || current.lifecycle != VirtualDisplayLifecycle.ACTIVE) return null
        if (current.ownerRunId.isNotBlank() && current.ownerRunId != ownerRunId) return null
        if (current.ownerRunId.isBlank()) {
            val claimed = current.copy(ownerRunId = ownerRunId, previewOwnerRunId = "", ownershipGeneration = current.ownershipGeneration + 1L)
            modeManager.syncFromSnapshotLocked(claimed)
            mutableSnapshots.value = claimed.copy(machineState = modeManager.stateMachine.current)
        }
        mutableSnapshots.value.lease
    }

    fun releaseLease(lease: VirtualDisplayLease?): Boolean {
        if (lease == null) return false
        return lock.withLock {
            val current = mutableSnapshots.value
            if (current.lease != lease) return false
            modeManager.onLeaseReleasedLocked("lease_released")
            mutableSnapshots.value = current.copy(
                ownerRunId = "", previewOwnerRunId = current.ownerRunId,
                userControlling = false, expandedForUser = false,
                interventionReason = null, interventionPrompt = "",
                ownershipGeneration = current.ownershipGeneration + 1L,
                machineState = modeManager.stateMachine.current,
            )
            unownedSinceElapsedMs = SystemClock.elapsedRealtime()
            true
        }
    }

    fun ensureVirtualDisplay(context: Context, rootAvailable: () -> Boolean = { RootAccess.isGranted }, ownerRunId: String = "", expectedLease: VirtualDisplayLease? = null): Int? =
        lifecycleOps.ensureVirtualDisplay(context, rootAvailable, ownerRunId, expectedLease)

    fun launchAppOnVirtualDisplay(context: Context, packageName: String, appName: String, launchIntent: Intent, rootAvailable: () -> Boolean = { RootAccess.isGranted }, ownerRunId: String = "", lease: VirtualDisplayLease? = null): Int? =
        lifecycleOps.launchAppOnVirtualDisplay(context, packageName, appName, launchIntent, rootAvailable, ownerRunId, lease)

    fun openUriOnVirtualDisplay(context: Context, intent: Intent, targetLabel: String, rootAvailable: () -> Boolean = { RootAccess.isGranted }, ownerRunId: String = "", lease: VirtualDisplayLease? = null): Int? =
        lifecycleOps.openUriOnVirtualDisplay(context, intent, targetLabel, rootAvailable, ownerRunId, lease)

    fun handoffToMainDisplay(context: Context, rootAvailable: () -> Boolean = { RootAccess.isGranted }, ownerRunId: String = "", lease: VirtualDisplayLease? = null): Boolean =
        lifecycleOps.handoffToMainDisplay(context, rootAvailable, ownerRunId, lease)

    fun captureScreenshotBitmap(waitUpToMs: Long = 450L, expectedDisplayId: Int? = null, expectedSessionId: String? = null, ownerRunId: String = "", lease: VirtualDisplayLease? = null): Bitmap? =
        lifecycleOps.captureScreenshotBitmap(waitUpToMs, expectedDisplayId, expectedSessionId, ownerRunId, lease)

    fun emitTapEffect(x: Int, y: Int, longPress: Boolean = false) = inputDispatcher.emitTapEffect(x, y, longPress)
    fun emitSwipeEffect(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 420) = inputDispatcher.emitSwipeEffect(x1, y1, x2, y2, durationMs)
    fun dispatchUserGesture(target: VirtualDisplayGestureTarget, fromX: Float, fromY: Float, toX: Float, toY: Float, swipeMs: Int?, longPress: Boolean, rootAvailable: () -> Boolean = { RootAccess.isGranted }, withControl: ((() -> Unit) -> Boolean)): Boolean =
        inputDispatcher.dispatchUserGesture(target, fromX, fromY, toX, toY, swipeMs, longPress, rootAvailable, withControl)
    fun retry(context: Context, owner: String, sessionId: String): Boolean = lifecycleOps.retry(context, owner, sessionId)

    fun release(context: Context? = null, rootAvailable: () -> Boolean = { RootAccess.isGranted }, ownerRunId: String = "", lease: VirtualDisplayLease? = null) {
        lock.withLock {
            val current = mutableSnapshots.value
            if (lease != null) { if (current.lease != lease) return }
            else if (!ownedByCallerLocked(null, ownerRunId)) return
            releaseGeneration.incrementAndGet()
            if (!hasResourcesLocked() && mutableSnapshots.value.lifecycle == VirtualDisplayLifecycle.IDLE) {
                launchHealth.resetRecoveryStateLocked()
                modeManager.stateMachine.dispatch(VirtualDisplayEvent.Release("noop"))
                // Ownership can already be reserved before the first surface is allocated.
                mutableSnapshots.value = VirtualDisplaySnapshot.Inactive
                return
            }
            if (current.active || current.lifecycle != VirtualDisplayLifecycle.IDLE) {
                mutableSnapshots.value = current.copy(active = false, lifecycle = VirtualDisplayLifecycle.RELEASING, userControlling = false, frame = null, touchEffect = null)
            }
            releaseResourcesLocked(context, rootAvailable, restoreAudio = true)
            launchHealth.resetRecoveryStateLocked()
            currentSessionId = ""
            transport.resetStateLocked()
            controllerContext = null
            modeManager.stateMachine.dispatch(VirtualDisplayEvent.Release("released"))
            mutableSnapshots.value = VirtualDisplaySnapshot.Inactive
        }
    }

    fun shutdownExecutors() = lock.withLock { disposed = true; launchHealth.shutdown(); inputDispatcher.shutdown() }
    fun releaseCurrent(context: Context?, rootAvailable: () -> Boolean = { RootAccess.isGranted }) =
        lock.withLock { release(context, rootAvailable, ownerRunId = mutableSnapshots.value.ownerRunId) }

    fun releaseForOwner(ownerRunId: String, context: Context?, expectedReleaseGeneration: Long? = null): Boolean = lock.withLock {
        if (expectedReleaseGeneration != null && releaseGeneration.get() != expectedReleaseGeneration) return false
        val current = mutableSnapshots.value
        if (ownerRunId.isBlank() || (current.ownerRunId != ownerRunId && (current.ownerRunId.isNotBlank() || current.previewOwnerRunId != ownerRunId))) return false
        releaseCurrent(context)
        true
    }

    fun releaseIfIdle(nowElapsedMs: Long, idleAfterMs: Long): Boolean = lock.withLock {
        val current = mutableSnapshots.value
        if (!current.active || current.ownerRunId.isNotBlank() || current.userControlling ||
            current.materializingToMain || unownedSinceElapsedMs <= 0L || nowElapsedMs - unownedSinceElapsedMs < idleAfterMs
        ) return false
        releaseCurrent(controllerContext)
        true
    }

    fun refreshLaunchObservation(lease: VirtualDisplayLease): VirtualDisplaySnapshot? {
        val current = mutableSnapshots.value
        if (current.lease != lease) return null
        if (current.awaitingTargetWindow) {
            launchHealth.probeTargetWindow(VirtualDisplayHealthProbe(lease.sessionId, lease.displayId, healthScheduleGeneration.get()))
        }
        return mutableSnapshots.value.takeIf { it.lease == lease }
    }

    fun isHealthProbeCurrentLocked(probe: VirtualDisplayHealthProbe, snapshot: VirtualDisplaySnapshot): Boolean =
        launchHealth.isHealthProbeCurrentLocked(probe, snapshot)

    fun isRecoveryInFlightForTest(): Boolean = lock.withLock { launchHealth.recoveryInFlight }

    fun requestRecoveryForTest(
        context: Context,
        rootAvailable: () -> Boolean,
        failureReason: String,
        probe: VirtualDisplayHealthProbe,
    ) = lifecycleOps.requestRecovery(context, rootAvailable, failureReason, probe)

    private fun releaseResourcesLocked(context: Context?, rootAvailable: () -> Boolean, restoreAudio: Boolean) {
        activeDisplayId = Display.DEFAULT_DISPLAY
        launchHealth.cancelHealthCheckLocked()
        if (restoreAudio && audioFocus.hasMutedPackagesLocked()) audioFocus.restoreMutedPackages(context, controllerContext, rootAvailable)
        transport.releaseResourcesLocked()
        framePipeline.stopLocked()
    }

    private fun hasResourcesLocked(): Boolean = framePipeline.hasResourcesLocked() || transport.hasResourcesLocked()
    private fun isCurrentDisplayHealthyLocked(context: Context): Boolean =
        framePipeline.currentReaderLocked() != null && transport.isDisplayHealthyLocked(context, activeDisplayId)
}

internal fun virtualDisplayEnabled(): Boolean = VirtualDisplayController.host?.enabled() == true
