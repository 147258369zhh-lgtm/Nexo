package io.github.mangi.nexo.fork.meeting

/** A batch obtains all its slots before launching any coroutine. Only accepted output is committed. */
class MeetingOutputBudget(limit: Int) {
    var available = limit
        private set

    inner class Slot(val limit: Int) {
        private var closed = false

        fun settle(used: Int) = synchronized(this@MeetingOutputBudget) {
            if (closed) return@synchronized
            require(used in 0..limit)
            available += limit - used
            closed = true
        }
    }

    @Synchronized
    fun reserve(count: Int): List<Slot> {
        require(count >= 0)
        if (count == 0) return emptyList()
        if (available < count) return emptyList()
        val each = available / count
        val extras = available % count
        available = 0
        return List(count) { Slot(each + if (it < extras) 1 else 0) }
    }

    suspend fun <T> batch(count: Int, run: suspend (List<Slot>) -> T): T {
        val slots = reserve(count)
        check(slots.size == count) { "MEETING_OUTPUT_LIMIT" }
        return try { run(slots) } finally { slots.forEach { it.settle(0) } }
    }
}
