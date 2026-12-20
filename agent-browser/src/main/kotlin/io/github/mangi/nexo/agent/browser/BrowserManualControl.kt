package io.github.mangi.nexo.agent.browser

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Wait outside registry/tab locks. UI threads never join an agent wait. */
internal class BrowserManualControl {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    @Volatile private var active = false

    fun set(taken: Boolean) = lock.withLock {
        active = taken
        if (!taken) changed.signalAll()
    }

    fun <T> aroundAgentAction(handoff: Boolean, checkCancellation: () -> Unit, operation: () -> T): T {
        if (handoff || android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return operation()
        awaitRelease(checkCancellation)
        val result = operation()
        awaitRelease(checkCancellation)
        return result
    }

    private fun awaitRelease(checkCancellation: () -> Unit) {
        while (active) {
            checkCancellation()
            lock.withLock {
                if (active) changed.await(100L, TimeUnit.MILLISECONDS)
            }
        }
        checkCancellation()
    }

    fun tryAcquireAll(registryLock: ReentrantLock, tabIds: () -> Collection<String>, lockForTab: (String) -> ReentrantLock): List<ReentrantLock>? {
        val acquired = mutableListOf<ReentrantLock>()
        if (!registryLock.tryLock()) return null
        acquired += registryLock
        val ids = tabIds().distinct().sorted()
        for (id in ids) {
            val l = lockForTab(id)
            if (!l.tryLock()) {
                acquired.asReversed().forEach(ReentrantLock::unlock)
                return null
            }
            acquired += l
        }
        return acquired
    }
}
