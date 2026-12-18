package io.github.mangi.nexo.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Admission control only for optional startup work. Input never waits on the work mutex. */
class StartupIdleGate(
    private val now: () -> Long,
    private val quietMs: Long = 1_000,
    private val headlessGraceMs: Long = 8_000,
) {
    private val created = now()
    private var lastInput = created
    private var drawn = false
    private var restored = false
    private var seenUi = false
    private val windows = mutableSetOf<Any>()
    private val held = mutableSetOf<Any>()
    private val signal = MutableStateFlow(0L)
    private val worker = Mutex()

    @Synchronized fun foreground(owner: Any, value: Boolean) {
        val changed = if (value) windows.add(owner) else windows.remove(owner)
        if (changed) {
            seenUi = true
            lastInput = now()
            signal.value++
        }
    }
    @Synchronized fun drawn() { if (!drawn) { drawn = true; lastInput = now(); signal.value++ } }
    @Synchronized fun restored() { if (!restored) { restored = true; lastInput = now(); signal.value++ } }

    // Keystrokes only extend the deadline: no per-character job, allocation or wake-up.
    @Synchronized fun interaction() { lastInput = now() }
    @Synchronized fun hold(owner: Any, active: Boolean) {
        if (if (active) held.add(owner) else held.remove(owner)) {
            lastInput = now()
            signal.value++
        }
    }

    // null = wait for a real state transition, positive = recheck at the deadline, 0 = eligible.
    @Synchronized fun waitMs(foregroundOnly: Boolean): Long? = when {
        windows.isEmpty() && foregroundOnly -> null
        windows.isEmpty() && !seenUi -> (headlessGraceMs - (now() - created)).coerceAtLeast(0)
        windows.isEmpty() -> 0L
        !drawn || !restored || held.isNotEmpty() -> null
        else -> (quietMs - (now() - lastInput)).coerceAtLeast(0)
    }

    suspend fun <T> runWhenIdle(foregroundOnly: Boolean, block: suspend () -> T): T {
        while (true) {
            // Capture the generation first: no lost wake-up between the inspection and collection.
            val stamp = signal.value
            val wait = waitMs(foregroundOnly)
            if (wait == null) signal.first { it != stamp }
            else if (wait > 0) withTimeoutOrNull(wait) { signal.first { it != stamp } }
            else worker.withLock {
                // Input or another job may have arrived while queued. Never hold the lane waiting for UI.
                if (waitMs(foregroundOnly) == 0L) return block()
            }
        }
    }
}
