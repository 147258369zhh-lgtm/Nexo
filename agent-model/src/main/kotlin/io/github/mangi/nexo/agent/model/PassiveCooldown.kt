package io.github.mangi.nexo.agent.model

/** Only real upstream throttling and server failures affect future requests. */
val AgentModelFailure.isPassiveFailure: Boolean
    get() = code == "HTTP_429" || (code.startsWith("HTTP_") && (code.removePrefix("HTTP_").toIntOrNull() ?: 0) in 500..599)

/** No timer or network probe. After three failures only one real caller can try again. */
class PassiveCooldown<K>(private val defaultMs: Long) {
    private data class State(val failures: Int, val until: Long, var probing: Boolean = false)
    private val states = mutableMapOf<K, State>()

    @Synchronized
    fun remaining(key: K, now: Long): Long {
        val state = states[key] ?: return 0L
        if (state.probing) return 1L
        if (state.until <= now) return 0L
        return (state.until - now).takeIf { it > 0 } ?: Long.MAX_VALUE
    }

    @Synchronized
    fun acquire(key: K, now: Long): Boolean {
        if (remaining(key, now) != 0L) return false
        states[key]?.let { if (it.failures >= 3) it.probing = true }
        return true
    }

    @Synchronized
    fun failed(key: K, failure: AgentModelFailure, now: Long) {
        if (!failure.isPassiveFailure) return
        val previous = states[key]
        val count = ((previous?.failures ?: 0) + 1).coerceAtMost(3)
        val delay = failure.retryAfterMs ?: if (count == 3) 30_000L else defaultMs
        val deadline = if (now > Long.MAX_VALUE - delay) Long.MAX_VALUE else now + delay
        states[key] = State(count, maxOf(previous?.until ?: Long.MIN_VALUE, deadline))
    }

    @Synchronized
    fun succeeded(key: K, now: Long) {
        // An earlier concurrent request must not clear a newer Retry-After.
        if ((states[key]?.until ?: Long.MIN_VALUE) > now) return
        states.remove(key)
    }

    @Synchronized
    fun release(key: K) {
        states[key]?.probing = false
    }

    @Synchronized
    fun needsRouting(now: Long, matches: (K) -> Boolean) = states.any { (key, state) ->
        matches(key) && (state.until > now || state.failures >= 3)
    }
}
