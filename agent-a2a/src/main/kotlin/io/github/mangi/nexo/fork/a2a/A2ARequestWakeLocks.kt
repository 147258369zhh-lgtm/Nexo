package io.github.mangi.nexo.fork.a2a

import android.content.Context
import android.os.PowerManager

class A2ARequestWakeLocks internal constructor(
    private val context: Context,
    private val destroyed: () -> Boolean,
) {
    private val wakeLockMutex = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeWakeRequests = 0

    /** Acquires a bounded partial wake lock solely while an inbound request is actively executing. */
    fun acquireRequestWakeLock(timeoutMs: Long = REQUEST_WAKELOCK_TIMEOUT_MS) {
        if (destroyed()) return
        val boundedMs = timeoutMs.coerceIn(MIN_REQUEST_WAKELOCK_MS, MAX_REQUEST_WAKELOCK_MS)
        synchronized(wakeLockMutex) {
            if (destroyed()) return
            activeWakeRequests += 1
            val lock = wakeLock ?: context.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Nexo:A2AInboundRequest")
                ?.apply { setReferenceCounted(false) }
                ?.also { wakeLock = it }
            runCatching { lock?.acquire(boundedMs) }
        }
    }

    /** Immediately releases the request wake lock once no inbound requests remain active. */
    fun releaseRequestWakeLock() {
        synchronized(wakeLockMutex) {
            activeWakeRequests = (activeWakeRequests - 1).coerceAtLeast(0)
            if (activeWakeRequests == 0) {
                runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
            }
        }
    }

    fun <T> withRequestWakeLock(
        timeoutMs: Long = REQUEST_WAKELOCK_TIMEOUT_MS,
        block: () -> T,
    ): T {
        acquireRequestWakeLock(timeoutMs)
        return try {
            block()
        } finally {
            releaseRequestWakeLock()
        }
    }

    fun isWakeLockHeld(): Boolean = synchronized(wakeLockMutex) {
        wakeLock?.isHeld == true
    }

    internal fun releaseAll() {
        synchronized(wakeLockMutex) {
            activeWakeRequests = 0
            runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
            wakeLock = null
        }
    }

    private companion object {
        private const val MIN_REQUEST_WAKELOCK_MS = 1_000L
        private const val REQUEST_WAKELOCK_TIMEOUT_MS = 60_000L
        private const val MAX_REQUEST_WAKELOCK_MS = 180_000L
    }
}
