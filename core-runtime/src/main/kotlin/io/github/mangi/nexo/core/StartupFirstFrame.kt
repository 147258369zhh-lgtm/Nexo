package io.github.mangi.nexo.core

import android.os.SystemClock

object StartupFirstFrame {
    private val gate = StartupIdleGate(SystemClock::uptimeMillis)
    fun notifyDrawn() = gate.drawn()
    fun notifyConversationUiReady() = gate.restored()
    fun foreground(owner: Any, active: Boolean) = gate.foreground(owner, active)
    fun interaction() = gate.interaction()
    fun hold(owner: Any, active: Boolean) = gate.hold(owner, active)
    suspend fun <T> optional(name: String, foregroundOnly: Boolean = false, block: suspend () -> T): T =
        gate.runWhenIdle(foregroundOnly) { traceStartup(name, block) }
}
