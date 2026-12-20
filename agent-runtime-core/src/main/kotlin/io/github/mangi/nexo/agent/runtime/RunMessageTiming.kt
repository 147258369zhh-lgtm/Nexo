package io.github.mangi.nexo.agent.runtime

/** Per-projector elapsed time. Replay must not write request telemetry or count a second run. */
class RunMessageTiming(private val nowElapsedRealtime: () -> Long) {
    private val thinkingStartedAt = mutableMapOf<String, Long>()
    private val runStartedAt = mutableMapOf<String, Long>()
    private val roundStartedAt = mutableMapOf<String, Long>()
    private val blockFirstTextAt = mutableMapOf<String, Long>()
    private val roundUpstreamRoute = mutableMapOf<String, String>()

    fun startRun(runId: String) {
        runStartedAt.putIfAbsent(runId, nowElapsedRealtime())
    }

    fun startRound(runId: String, round: Int) {
        val now = nowElapsedRealtime()
        runStartedAt.putIfAbsent(runId, now)
        roundStartedAt.putIfAbsent("$runId:$round", now)
    }

    fun startRequest(runId: String, round: Int) {
        val now = nowElapsedRealtime()
        runStartedAt.putIfAbsent(runId, now)
        roundStartedAt["$runId:$round"] = now
    }

    fun response(runId: String, event: AgentEvent.ProviderResponseStarted) {
        event.formatUpstreamRouteLabel()?.let { label ->
            roundUpstreamRoute["$runId:${event.round}"] = label
        }
    }

    fun recordText(runId: String, round: Int, assistantId: String): String? {
        val now = nowElapsedRealtime()
        runStartedAt.putIfAbsent(runId, now)
        roundStartedAt.putIfAbsent("$runId:$round", now)
        blockFirstTextAt.putIfAbsent(assistantId, now)
        return roundUpstreamRoute["$runId:$round"]
    }

    fun route(runId: String, round: Int): String? = roundUpstreamRoute["$runId:$round"]

    fun elapsedText(runId: String, id: String, round: Int?): Pair<Long?, Long?> {
        val started = round?.let { roundStartedAt["$runId:$it"] } ?: runStartedAt[runId] ?: blockFirstTextAt[id]
        val now = nowElapsedRealtime()
        val dur = started?.let { (now - it).takeIf { elapsed -> elapsed > 0L } }
        val ttft = if (started != null && dur != null) {
            blockFirstTextAt[id]?.let { first -> (first - started).takeIf { offset -> offset in 1L until dur } }
        } else null
        return dur to ttft
    }

    fun finishedThinkingSeconds(id: String): Int? = thinkingStartedAt[id]?.let { startedAt ->
        ((nowElapsedRealtime() - startedAt) / 1000).toInt().coerceAtLeast(0)
    }

    fun elapsedSeconds(thinkingId: String): Int {
        val startedAt = thinkingStartedAt.getOrPut(thinkingId, nowElapsedRealtime)
        return ((nowElapsedRealtime() - startedAt) / 1000).toInt().coerceAtLeast(0)
    }

    fun clearRun(runId: String) {
        thinkingStartedAt.keys.removeAll { it.startsWith("$runId-thinking-") }
        runStartedAt.remove(runId)
        roundStartedAt.keys.removeAll { it.startsWith("$runId:") }
        blockFirstTextAt.keys.removeAll { isAssistantMessageForRun(it, runId) }
        roundUpstreamRoute.keys.removeAll { it.startsWith("$runId:") }
    }
}
