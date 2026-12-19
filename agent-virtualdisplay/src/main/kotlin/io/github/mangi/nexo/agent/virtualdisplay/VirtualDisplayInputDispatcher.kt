package io.github.mangi.nexo.agent.virtualdisplay

import android.content.Context
import android.os.SystemClock
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Dispatches manual touch gestures from Mode B preview canvas to the virtual display
 * and publishes tap/swipe visual touch effects.
 */
internal class VirtualDisplayInputDispatcher(
    private val lock: ReentrantLock,
    private val snapshots: MutableStateFlow<VirtualDisplaySnapshot>,
    private val isVirtualDisplayEnabled: () -> Boolean,
    private val contextProvider: () -> Context?,
) {
    private val manualBusy = AtomicBoolean()
    private val touchSequenceGenerator = AtomicLong(0L)
    private val manualInputExecutor = Executors.newSingleThreadExecutor { action ->
        Thread(action, "nexo-vd-manual-input").apply { isDaemon = true }
    }

    fun emitTapEffect(x: Int, y: Int, longPress: Boolean = false) {
        lock.withLock {
            val current = snapshots.value
            if (!current.active || current.width <= 0 || current.height <= 0) return
            val effect = VirtualTouchEffect.Tap(
                sequence = touchSequenceGenerator.incrementAndGet(),
                createdAtMs = SystemClock.uptimeMillis(),
                normalizedX = (x.toFloat() / current.width).coerceIn(0f, 1f),
                normalizedY = (y.toFloat() / current.height).coerceIn(0f, 1f),
                longPress = longPress,
            )
            snapshots.value = current.copy(touchEffect = effect)
        }
    }

    fun emitSwipeEffect(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 420) {
        lock.withLock {
            val current = snapshots.value
            if (!current.active || current.width <= 0 || current.height <= 0) return
            val effect = VirtualTouchEffect.Swipe(
                sequence = touchSequenceGenerator.incrementAndGet(),
                createdAtMs = SystemClock.uptimeMillis(),
                startX = (x1.toFloat() / current.width).coerceIn(0f, 1f),
                startY = (y1.toFloat() / current.height).coerceIn(0f, 1f),
                endX = (x2.toFloat() / current.width).coerceIn(0f, 1f),
                endY = (y2.toFloat() / current.height).coerceIn(0f, 1f),
                durationMs = durationMs.coerceIn(160, 1_500),
            )
            snapshots.value = current.copy(touchEffect = effect)
        }
    }

    fun dispatchUserGesture(
        target: VirtualDisplayGestureTarget,
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        swipeMs: Int?,
        longPress: Boolean,
        rootAvailable: () -> Boolean = { RootAccess.isGranted },
        withControl: ((() -> Unit) -> Boolean),
    ): Boolean {
        val before = snapshots.value
        if (!isVirtualDisplayEnabled() || !target.matches(before) ||
            !listOf(fromX, fromY, toX, toY).all { it.isFinite() && it in 0f..1f } ||
            !manualBusy.compareAndSet(false, true)
        ) {
            return false
        }
        val x1 = (fromX * (target.width - 1)).roundToInt()
        val y1 = (fromY * (target.height - 1)).roundToInt()
        val x2 = (toX * (target.width - 1)).roundToInt()
        val y2 = (toY * (target.height - 1)).roundToInt()
        val duration = swipeMs?.coerceIn(180, 900) ?: if (longPress) 650 else 55
        try {
            manualInputExecutor.execute {
                try {
                    var outcome = VirtualDisplayInputOutcome.REJECTED
                    withControl {
                        if (target.matches(snapshots.value)) {
                            val ctx = contextProvider()
                            val result = VirtualDisplayController.host?.gesture(
                                ctx, target, x1, y1, x2, y2, duration, swipeMs != null,
                            )
                            outcome = when {
                                result?.ok == true -> VirtualDisplayInputOutcome.SENT
                                result?.code == "ACTION_OUTCOME_UNKNOWN" -> VirtualDisplayInputOutcome.UNCONFIRMED
                                result?.code == "DISPLAY_LEASE_EXPIRED" -> VirtualDisplayInputOutcome.REJECTED
                                (result == null || result.code == "GESTURE_NOT_DISPATCHED") -> {
                                    tryPrivilegedOrRootFallback(ctx, target, x1, y1, x2, y2, swipeMs, longPress, duration, rootAvailable)
                                }
                                else -> VirtualDisplayInputOutcome.REJECTED
                            }
                        }
                    }
                    publishInputOutcome(target, outcome, x1, y1, x2, y2, swipeMs, longPress, duration)
                } catch (_: Exception) {
                    publishInputOutcome(target, VirtualDisplayInputOutcome.UNCONFIRMED, x1, y1, x2, y2, swipeMs, longPress, duration)
                } finally {
                    manualBusy.set(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            manualBusy.set(false)
            return false
        }
        return true
    }

    private fun tryPrivilegedOrRootFallback(
        context: Context?,
        target: VirtualDisplayGestureTarget,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        swipeMs: Int?,
        longPress: Boolean,
        duration: Int,
        rootAvailable: () -> Boolean,
    ): VirtualDisplayInputOutcome {
        VirtualDisplayPrivilegedOpsBridge.resolve(context)?.let { ops ->
            val opResult = lock.withLock {
                if (!isVirtualDisplayEnabled() || !target.matches(snapshots.value)) return VirtualDisplayInputOutcome.REJECTED
                runCatching {
                    val displayId = target.lease.displayId
                    when {
                        swipeMs != null -> ops.injectSwipe(displayId, x1, y1, x2, y2, duration)
                        longPress -> ops.injectLongPress(displayId, x2, y2, duration)
                        else -> ops.injectTap(displayId, x2, y2)
                    }
                }.getOrNull()
            }
            if (opResult != null) {
                return when {
                    opResult.ok -> VirtualDisplayInputOutcome.SENT
                    opResult.outcomeUnknown -> VirtualDisplayInputOutcome.UNCONFIRMED
                    else -> VirtualDisplayInputOutcome.REJECTED
                }
            }
        }
        if (!rootAvailable()) return VirtualDisplayInputOutcome.REJECTED
        val exec = BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = rootAvailable)
        return try {
            var commandResult: BoundedRootCommandExecutor.Result? = null
            val displayId = target.lease.displayId
            val gesture = if (swipeMs != null || longPress) "swipe $x1 $y1 $x2 $y2 $duration" else "tap $x2 $y2"
            lock.withLock {
                if (isVirtualDisplayEnabled() && target.matches(snapshots.value)) {
                    commandResult = exec.execute("input -d $displayId $gesture", timeoutMillis = 5_000L)
                }
            }
            val command = commandResult
            when {
                command == null -> VirtualDisplayInputOutcome.REJECTED
                command.exitCode == 0 && !command.timedOut && command.errorCode.isBlank() -> VirtualDisplayInputOutcome.SENT
                command.errorCode in setOf("ROOT_REQUIRED", "ROOT_UNAVAILABLE", "ROOT_EXECUTOR_CLOSED") -> VirtualDisplayInputOutcome.REJECTED
                else -> VirtualDisplayInputOutcome.UNCONFIRMED
            }
        } finally {
            exec.close()
        }
    }

    private fun publishInputOutcome(
        target: VirtualDisplayGestureTarget,
        outcome: VirtualDisplayInputOutcome,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        swipeMs: Int?,
        longPress: Boolean,
        duration: Int,
    ) = lock.withLock {
        if (target.matches(snapshots.value)) {
            if (outcome == VirtualDisplayInputOutcome.SENT) {
                if (swipeMs != null) emitSwipeEffect(x1, y1, x2, y2, duration) else emitTapEffect(x2, y2, longPress)
            }
            snapshots.value = snapshots.value.copy(
                inputResult = VirtualDisplayInputResult(touchSequenceGenerator.incrementAndGet(), outcome),
            )
        }
    }

    fun shutdown() {
        manualInputExecutor.shutdownNow()
    }
}
