package io.github.mangi.nexo.agent.accessibility

import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

class AccessibilityWindows(private val service: AccessibilityNodeHost) {
    private val windowChangeLock = ReentrantLock()
    private val windowChanged = windowChangeLock.newCondition()

    fun packageWindowVisibility(packageName: String): PackageWindowVisibility =
        service.runOnMainSync {
            val activeRoot = service.platformService.rootInActiveWindow
            if (activeRoot?.packageName?.toString() == packageName) {
                return@runOnMainSync PackageWindowVisibility.VISIBLE
            }
            var inspectedRoot = activeRoot != null
            var hasUnknownRelevantWindow = false
            for (window in service.platformService.windows.orEmpty()) {
                val root = window.root
                if (root == null) {
                    if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION || window.isActive || window.isFocused) {
                        hasUnknownRelevantWindow = true
                    }
                    continue
                }
                inspectedRoot = true
                if (root.packageName?.toString() == packageName) {
                    return@runOnMainSync PackageWindowVisibility.VISIBLE
                }
            }
            if (inspectedRoot && !hasUnknownRelevantWindow) PackageWindowVisibility.GONE
            else PackageWindowVisibility.UNKNOWN
        } ?: PackageWindowVisibility.UNKNOWN

    fun awaitPackageWindowGone(
        packageName: String,
        timeoutMillis: Long,
        minimumWaitMillis: Long,
        stableMillis: Long,
    ): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return false
        return awaitStableAbsence(
            timeoutMillis, minimumWaitMillis, stableMillis,
            visibility = { packageWindowVisibility(packageName) },
            nowMs = SystemClock::elapsedRealtime,
            awaitChange = ::awaitWindowChanged,
        )
    }

    fun signalWindowChanged() {
        windowChangeLock.lock()
        try {
            windowChanged.signalAll()
        } finally {
            windowChangeLock.unlock()
        }
    }

    private fun awaitWindowChanged(timeoutMillis: Long) {
        windowChangeLock.lockInterruptibly()
        try {
            windowChanged.await(timeoutMillis, TimeUnit.MILLISECONDS)
        } finally {
            windowChangeLock.unlock()
        }
    }
}

internal fun awaitStableAbsence(
    timeoutMillis: Long,
    minimumWaitMillis: Long,
    stableMillis: Long,
    visibility: () -> PackageWindowVisibility,
    nowMs: () -> Long,
    awaitChange: (Long) -> Unit,
): Boolean {
    val startedAt = nowMs()
    val deadline = startedAt + timeoutMillis.coerceIn(200L, 2_000L)
    var absentSince: Long? = null
    try {
        do {
            if (Thread.currentThread().isInterrupted) return false
            val state = visibility()
            val now = nowMs()
            if (Thread.currentThread().isInterrupted || now >= deadline) return false
            when (state) {
                PackageWindowVisibility.VISIBLE, PackageWindowVisibility.UNKNOWN -> absentSince = null
                PackageWindowVisibility.GONE -> {
                    val first = absentSince ?: now
                    absentSince = first
                    if (now - startedAt >= minimumWaitMillis && now - first >= stableMillis) return true
                }
            }
            awaitChange((deadline - now).coerceAtMost(80L))
        } while (nowMs() < deadline)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    }
    return false
}
