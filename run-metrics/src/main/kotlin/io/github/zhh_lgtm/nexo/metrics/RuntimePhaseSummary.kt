package io.github.zhh_lgtm.nexo.metrics

enum class RuntimePhase {
    APPROVAL_WAIT, TASK_QUEUE, AUTH_DISCOVERY, AUTH_BROWSER, AUTH_EXCHANGE, AUTH_RESOURCE,
    VOICE_CAPTURE_AND_ASR, VOICE_REFINEMENT, VOICE_AGENT, VOICE_FIRST_AUDIO, VOICE_PLAYBACK,
}

enum class RuntimePhaseOutcome { SUCCESS, REJECTED, TIMED_OUT, CANCELLED, FAILURE }

data class RuntimePhaseMetricSample(
    val phase: String,
    val completedAt: Long,
    val elapsedMs: Long,
    val outcome: String,
)

data class RuntimePhaseSummary(
    val phase: RuntimePhase,
    val count: Int,
    val failures: Int,
    val p50Ms: Long?,
)

object RuntimePhaseSummarizer {
    fun summarize(samples: List<RuntimePhaseMetricSample>): List<RuntimePhaseSummary> =
        samples.groupBy { it.phase }.mapNotNull { (phase, values) ->
            val kind = RuntimePhase.entries.firstOrNull { it.name == phase } ?: return@mapNotNull null
            val success = values.filter { it.outcome == RuntimePhaseOutcome.SUCCESS.name }
                .map { it.elapsedMs }.sorted()
            val middle = success.size / 2
            val median = if (success.isEmpty()) null else if (success.size % 2 == 1) success[middle]
                else success[middle - 1] + (success[middle] - success[middle - 1]) / 2
            RuntimePhaseSummary(kind, values.size, values.count {
                it.outcome == RuntimePhaseOutcome.FAILURE.name || it.outcome == RuntimePhaseOutcome.TIMED_OUT.name
            }, median)
        }.sortedBy { it.phase.ordinal }
}
