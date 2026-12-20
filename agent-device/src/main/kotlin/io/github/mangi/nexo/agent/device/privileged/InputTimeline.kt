package io.github.mangi.nexo.agent.device.privileged

import java.util.concurrent.locks.LockSupport

/** Relative deadlines use a monotonic clock and remain interruptible. */
class InputTimeline(
    private val nowNanos: () -> Long = System::nanoTime,
    private val parkNanos: (Long) -> Unit = LockSupport::parkNanos,
) {
    private val start = nowNanos()

    fun awaitOffsetMillis(offsetMs: Long) {
        val deadline = start + offsetMs.coerceAtLeast(0L) * 1_000_000L
        while (true) {
            if (Thread.interrupted()) throw InterruptedException("Input timeline interrupted")
            val remaining = deadline - nowNanos()
            if (remaining <= 0L) return
            parkNanos(remaining)
        }
    }
}

/** Sends a cancel at the last injected position when a started gesture fails. */
fun injectGestureTimeline(
    x1: Float, y1: Float, x2: Float, y2: Float,
    durationMs: Long, steps: Int,
    await: (Long) -> Unit,
    inject: (action: Int, x: Float, y: Float) -> Unit,
) {
    var x = x1
    var y = y1
    inject(0, x, y) // ACTION_DOWN
    try {
        for (i in 1..steps) {
            await(durationMs * i / steps)
            val fraction = i.toFloat() / steps
            val nextX = x1 + (x2 - x1) * fraction
            val nextY = y1 + (y2 - y1) * fraction
            inject(2, nextX, nextY) // ACTION_MOVE
            x = nextX
            y = nextY
        }
        if (steps == 0) await(durationMs)
        inject(1, x2, y2) // ACTION_UP
    } catch (failure: Throwable) {
        try {
            inject(3, x, y) // ACTION_CANCEL
        } catch (cancelFailure: Throwable) {
            failure.addSuppressed(cancelFailure)
        }
        throw failure
    }
}
