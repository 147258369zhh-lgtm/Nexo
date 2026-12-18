package io.github.mangi.nexo.agent.accessibility

/** Main-thread-owned, bounded generations. No window IPC in accessibility event callbacks. */
class AccessibilityWindowGenerations(private val capacity: Int = 256) {
    private val entries = LinkedHashMap<Int, Long>()
    private var sequence = 0L
    private var oldestGuaranteedGeneration = 0L

    init { require(capacity > 0) }

    fun bump(windowId: Int) {
        if (windowId < 0) return
        entries.remove(windowId)
        entries[windowId] = ++sequence
        if (entries.size > capacity) {
            val oldest = entries.entries.iterator()
            oldest.next()
            oldest.remove()
            oldestGuaranteedGeneration = ++sequence
        }
    }

    // An evicted ID never goes back to generation 0, even if Android reuses it.
    fun generation(windowId: Int): Long = entries[windowId] ?: oldestGuaranteedGeneration
}
