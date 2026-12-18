package io.github.zhh_lgtm.nexo.run

/** Monotonic elapsed-time state for Runtime's first-request diagnostic log. */
class RunTimingTracker(private val runStartedAt: Long) {
    data class FirstDeltaTiming(val requestElapsedMs: Long, val headersElapsedMs: Long)

    private val requestStartedAt = mutableMapOf<Int, Long>()
    private val responseStartedAt = mutableMapOf<Int, Long>()
    private val firstDeltaRounds = mutableSetOf<Int>()

    fun preparationElapsed(now: Long): Long = now - runStartedAt

    fun requestStarted(round: Int, now: Long): Long {
        requestStartedAt[round] = now
        return preparationElapsed(now)
    }

    fun responseStarted(round: Int, now: Long): Long {
        responseStartedAt[round] = now
        return elapsedSince(requestStartedAt[round], now)
    }

    fun firstDelta(round: Int, now: Long): FirstDeltaTiming? {
        if (!firstDeltaRounds.add(round)) return null
        return FirstDeltaTiming(
            requestElapsedMs = elapsedSince(requestStartedAt[round], now),
            headersElapsedMs = elapsedSince(responseStartedAt[round], now),
        )
    }

    private fun elapsedSince(startedAt: Long?, now: Long): Long = startedAt?.let { now - it } ?: -1L
}
