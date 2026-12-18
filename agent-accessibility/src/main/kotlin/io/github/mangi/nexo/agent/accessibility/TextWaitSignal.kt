package io.github.mangi.nexo.agent.accessibility

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class TextWaitSignal(private val targetDisplayId: Int? = null) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var revision = 0L
    private val displayRevisions = LinkedHashMap<Int, Long>(16, 0.75f, true)

    fun onChange(displayId: Int) {
        if (targetDisplayId != null && displayId != targetDisplayId) return
        lock.withLock {
            displayRevisions[displayId] = ++revision
            if (displayRevisions.size > 32) displayRevisions.remove(displayRevisions.keys.first())
            changed.signalAll()
        }
    }

    // Take the revision before scanning. A change during the scan also releases the next wait.
    fun beforeScan(previous: Long?, timeoutMs: Long, displayId: Int = checkNotNull(targetDisplayId)): Long {
        lock.lockInterruptibly()
        try {
            var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceIn(0, POLL_MS))
            fun currentRevision() = displayRevisions[displayId] ?: 0L
            while (previous == currentRevision() && remaining > 0) remaining = changed.awaitNanos(remaining)
            return currentRevision()
        } finally {
            lock.unlock()
        }
    }

    companion object {
        const val POLL_MS = 350L
    }
}

class TextWaitQuery(val text: String, val includeDesc: Boolean, val matchMode: String) {
    private val mode = matchMode.lowercase()
    private val regex = if (mode == "regex") runCatching { Regex(text) }.getOrNull() else null

    fun matches(nodeText: String, description: String): Boolean =
        matchesValue(nodeText) || includeDesc && matchesValue(description)

    private fun matchesValue(value: String): Boolean = when (mode) {
        "exact" -> value == text
        "prefix" -> value.startsWith(text)
        "regex" -> regex?.containsMatchIn(value) == true
        else -> value.contains(text, ignoreCase = true)
    }
}
