package io.github.mangi.nexo.agent.virtualdisplay

import android.graphics.Bitmap
import android.view.Display
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayInterventionReason
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayMode
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayState

/** 虚拟屏生命周期。底层显示不存在或桥进程退出后，由控制器进入恢复流程。 */
enum class VirtualDisplayLifecycle {
    IDLE,
    STARTING,
    ACTIVE,
    RECOVERING,
    FAILED,
    RELEASING,
}

/** 当前虚拟屏由哪条系统路径承载，用于诊断和 ROM 兼容降级。 */
enum class VirtualDisplayBackend {
    NONE,
    IN_PROCESS,
    ROOT_BRIDGE,
}

/** Flags accepted by display creation, not proof that the OS honored focus behavior. */
enum class VirtualDisplayFlagProfile(val wireValue: String) {
    TRUSTED_INTERACTIVE("trusted_interactive"),
    INTERACTIVE_COMPAT("interactive_compat"),
    CAPTURE_COMPAT("capture_compat"),
    UNKNOWN("unknown"),
}

/** Live accessibility observation of application-window focus on one display session. */
enum class VirtualDisplayFocusObservation(val wireValue: String) {
    UNKNOWN("unknown"),
    FOCUSED_APPLICATION_WINDOW("focused_application_window"),
    NO_FOCUSED_APPLICATION_WINDOW("no_focused_application_window"),
    UNAVAILABLE("unavailable"),
}

/** Exact capability for one active display session; it cannot survive ownership or session transfer. */
data class VirtualDisplayLease(
    val ownerRunId: String,
    val sessionId: String,
    val displayId: Int,
    val ownershipGeneration: Long = 0L,
)

/**
 * 虚拟屏画布内的微距触控视觉反馈。
 * 坐标全部归一化到 [0f, 1f]，与画布当前渲染尺寸解耦，在微缩镜与画廊视窗中均可精确绘制。
 */
sealed interface VirtualTouchEffect {
    val sequence: Long
    val createdAtMs: Long
    data class Tap(
        override val sequence: Long,
        override val createdAtMs: Long,
        val normalizedX: Float,
        val normalizedY: Float,
        val longPress: Boolean = false,
    ) : VirtualTouchEffect
    data class Swipe(
        override val sequence: Long,
        override val createdAtMs: Long,
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
        val durationMs: Int = 420,
    ) : VirtualTouchEffect
}

/**
 * Low-frequency session state. Live frames are an independent UI subscription.
 */
data class VirtualDisplaySnapshot(
    val active: Boolean = false,
    val displayId: Int = Display.DEFAULT_DISPLAY,
    val width: Int = 1080,
    val height: Int = 2400,
    val appName: String = "",
    val packageName: String = "",
    /** 用户是否已在画廊视窗内开启手动触控接管。 */
    val userControlling: Boolean = false,
    val manualInputGeneration: Long = 0,
    /** 是否正在执行从虚拟屏到物理主屏的破壁全屏放大动画。 */
    val materializingToMain: Boolean = false,
    /** 最新采集的画面帧。 */
    val frame: Bitmap? = null,
    /** 最近一次在虚拟屏内发生的手势光效。 */
    val touchEffect: VirtualTouchEffect? = null,
    /** 与 [displayId] 同生命周期的不透明会话标识，供诊断和恢复关联。 */
    val sessionId: String = "",
    /** Run that currently owns GUI access to this single shared virtual display; blank means reusable. */
    val ownerRunId: String = "",
    /** Completed Run whose preview remains available until reclaimed or idle cleanup. */
    val previewOwnerRunId: String = "",
    val ownershipGeneration: Long = 0L,
    val lifecycle: VirtualDisplayLifecycle = VirtualDisplayLifecycle.IDLE,
    val backend: VirtualDisplayBackend = VirtualDisplayBackend.NONE,
    val flagProfile: VirtualDisplayFlagProfile = VirtualDisplayFlagProfile.UNKNOWN,
    /** Window focus is sampled from AccessibilityWindows; display flags never set this value. */
    val focusObservation: VirtualDisplayFocusObservation = VirtualDisplayFocusObservation.UNKNOWN,
    val focusObservedAtElapsedMs: Long = 0L,
    val recoveryAttempt: Int = 0,
    val failureReason: String? = null,
    val startedAtElapsedMs: Long = 0L,
    val lastFrameAtElapsedMs: Long = 0L,
    val surfacePaused: Boolean = false,
    val awaitingTargetWindow: Boolean = false,
    val inputResult: VirtualDisplayInputResult? = null,
    /** Explicit 6-state machine projection synchronized by [VirtualDisplaySessionController]. */
    val machineState: VirtualDisplayState = VirtualDisplayState.Idle,
    val stepSummary: String = "",
    val interventionReason: VirtualDisplayInterventionReason? = null,
    val interventionPrompt: String = "",
    val expandedForUser: Boolean = false,
) {
    val visible: Boolean get() = lifecycle in visibleLifecycles
    val hasPicture: Boolean get() = lastFrameAtElapsedMs > 0L

    /** Projected 6-state machine state, falling back to legacy fields for reflection-seeded tests. */
    val effectiveState: VirtualDisplayState
        get() = if (machineState !is VirtualDisplayState.Idle) {
            machineState
        } else {
            when {
                lifecycle == VirtualDisplayLifecycle.STARTING ||
                    lifecycle == VirtualDisplayLifecycle.RECOVERING -> VirtualDisplayState.Starting(
                    sessionId = sessionId,
                    ownerRunId = ownerRunId,
                    recoveryAttempt = recoveryAttempt,
                    reason = failureReason.orEmpty(),
                )
                lifecycle == VirtualDisplayLifecycle.FAILED -> VirtualDisplayState.Failed(
                    sessionId = sessionId,
                    ownerRunId = ownerRunId,
                    code = failureReason.orEmpty(),
                    recoveryAttempt = recoveryAttempt,
                )
                active && lifecycle == VirtualDisplayLifecycle.ACTIVE && interventionReason != null ->
                    VirtualDisplayState.NeedsIntervention(
                        sessionId = sessionId,
                        ownerRunId = ownerRunId,
                        displayId = displayId,
                        reason = interventionReason,
                        prompt = interventionPrompt,
                        packageName = packageName,
                        appName = appName,
                    )
                active && lifecycle == VirtualDisplayLifecycle.ACTIVE && (expandedForUser || userControlling) ->
                    VirtualDisplayState.ExpandedForUser(
                        sessionId = sessionId,
                        ownerRunId = ownerRunId,
                        displayId = displayId,
                        packageName = packageName,
                        appName = appName,
                        manualTakeover = userControlling,
                        surfacePaused = surfacePaused,
                        stepSummary = stepSummary,
                    )
                active && lifecycle == VirtualDisplayLifecycle.ACTIVE ->
                    VirtualDisplayState.RunningBackground(
                        sessionId = sessionId,
                        ownerRunId = ownerRunId,
                        displayId = displayId,
                        packageName = packageName,
                        appName = appName,
                        stepSummary = stepSummary,
                        surfacePaused = surfacePaused,
                    )
                else -> VirtualDisplayState.Idle
            }
        }

    val effectiveMode: VirtualDisplayMode get() = effectiveState.mode
    val needsIntervention: Boolean get() = effectiveState is VirtualDisplayState.NeedsIntervention || interventionReason != null
    val supportsVoice: Boolean get() = false

    /** Observable progress, not a claim that the app accepted input. */
    val readiness: VirtualDisplayReadiness
        get() = when {
            lifecycle == VirtualDisplayLifecycle.RECOVERING -> VirtualDisplayReadiness.RECOVERING
            materializingToMain -> VirtualDisplayReadiness.MOVING
            lifecycle == VirtualDisplayLifecycle.STARTING -> VirtualDisplayReadiness.STARTING
            !active || lifecycle != VirtualDisplayLifecycle.ACTIVE -> VirtualDisplayReadiness.UNAVAILABLE
            failureReason == "HANDOFF_UNCONFIRMED" || failureReason == "LAUNCH_UNCONFIRMED" ||
                failureReason == "LAUNCH_REJECTED" -> VirtualDisplayReadiness.UNAVAILABLE
            surfacePaused -> VirtualDisplayReadiness.SURFACE_PAUSED
            !hasPicture -> VirtualDisplayReadiness.WAITING_FOR_FRAME
            awaitingTargetWindow -> VirtualDisplayReadiness.WAITING_FOR_WINDOW
            flagProfile == VirtualDisplayFlagProfile.CAPTURE_COMPAT -> VirtualDisplayReadiness.VIEW_ONLY
            else -> VirtualDisplayReadiness.READY
        }
    val canTryInput: Boolean get() = readiness == VirtualDisplayReadiness.READY

    /** A scoped observation that an application window reports isFocused=true. */
    val hasObservedApplicationWindowFocus: Boolean
        get() = focusObservation == VirtualDisplayFocusObservation.FOCUSED_APPLICATION_WINDOW

    fun hasFreshFrame(nowElapsedMs: Long, staleAfterMs: Long = FRAME_STALE_AFTER_MS): Boolean {
        if (startedAtElapsedMs < 0L || nowElapsedMs < startedAtElapsedMs) return false
        val frameAt = lastFrameAtElapsedMs.takeIf { it > 0L } ?: startedAtElapsedMs
        if (nowElapsedMs < frameAt) return false
        return nowElapsedMs - frameAt <= staleAfterMs
    }

    val lease: VirtualDisplayLease?
        get() = takeIf {
            active && lifecycle == VirtualDisplayLifecycle.ACTIVE &&
                ownerRunId.isNotBlank() && sessionId.isNotBlank()
        }?.let { VirtualDisplayLease(ownerRunId, sessionId, displayId, ownershipGeneration) }

    val aspectRatio: Float
        get() = if (width > 0 && height > 0) {
            width.toFloat() / height
        } else {
            9f / 19.5f
        }

    companion object {
        private val visibleLifecycles = setOf(
            VirtualDisplayLifecycle.STARTING,
            VirtualDisplayLifecycle.ACTIVE,
            VirtualDisplayLifecycle.RECOVERING,
            VirtualDisplayLifecycle.FAILED,
        )
        const val FRAME_STALE_AFTER_MS = 10_000L
        val Inactive = VirtualDisplaySnapshot()
    }
}

enum class VirtualDisplayReadiness {
    STARTING, RECOVERING, UNAVAILABLE, MOVING, SURFACE_PAUSED, WAITING_FOR_FRAME, WAITING_FOR_WINDOW, VIEW_ONLY, READY,
}

data class VirtualDisplayLaunchResult(
    val acceptedDisplayId: Int? = null,
    val snapshot: VirtualDisplaySnapshot? = null,
)

enum class VirtualDisplayInputOutcome { SENT, REJECTED, UNCONFIRMED }
data class VirtualDisplayInputResult(val sequence: Long, val outcome: VirtualDisplayInputOutcome)

/** The rendered content and manual-control epoch captured at the start of a gesture. */
data class VirtualDisplayGestureTarget(
    val lease: VirtualDisplayLease,
    val manualGeneration: Long,
    val width: Int,
    val height: Int,
) {
    fun matches(snapshot: VirtualDisplaySnapshot): Boolean = snapshot.lease == lease &&
        snapshot.userControlling && snapshot.canTryInput && snapshot.manualInputGeneration == manualGeneration &&
        snapshot.width == width && snapshot.height == height

    companion object {
        fun from(snapshot: VirtualDisplaySnapshot): VirtualDisplayGestureTarget? {
            val lease = snapshot.lease ?: return null
            if (!snapshot.userControlling || !snapshot.canTryInput) return null
            return VirtualDisplayGestureTarget(lease, snapshot.manualInputGeneration, snapshot.width, snapshot.height)
        }
    }
}

/** UI can subscribe to a session and state its preview size; it never owns a runtime controller. */
class VirtualDisplayPreviewSource(
    val frames: kotlinx.coroutines.flow.StateFlow<Bitmap?>,
    val requestHeight: (Int) -> Unit,
)
