package io.github.mangi.nexo.agent.runtime

import android.content.Context
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import io.github.zhh_lgtm.nexo.metrics.RuntimePhaseMetricSample
import io.github.zhh_lgtm.nexo.metrics.RuntimePhaseSummarizer

internal typealias RuntimePhase = io.github.zhh_lgtm.nexo.metrics.RuntimePhase
internal typealias RuntimePhaseOutcome = io.github.zhh_lgtm.nexo.metrics.RuntimePhaseOutcome
internal typealias RuntimePhaseSummary = io.github.zhh_lgtm.nexo.metrics.RuntimePhaseSummary

internal object RuntimePhaseMetrics {
    internal const val LIMIT = 4_096
    private const val MAX_DURATION = 7L * 24 * 60 * 60 * 1_000

    fun record(context: Context?, phase: RuntimePhase, elapsedMs: Long, outcome: RuntimePhaseOutcome, runId: String? = null) {
        val app = context?.applicationContext ?: return
        if (elapsedMs !in 0..MAX_DURATION) return
        val sample = RuntimePhaseSample(phase = phase.name, completedAt = System.currentTimeMillis(),
            elapsedMs = elapsedMs, outcome = outcome.name, runId = runId?.takeIf { it.isNotBlank() && it.length <= 288 })
        AgentMetricsWriters.recordPhase(app) {
            runCatching {
                val db = AgentMetricsDatabase.get(app)
                db.runInTransaction {
                    db.dao().insertPhase(sample)
                    db.dao().prunePhases(LIMIT)
                }
            }
        }
    }

    class Timer(private val context: Context?, private val phase: RuntimePhase, private val runId: String? = null) {
        private val started = context?.let { SystemClock.elapsedRealtime() }
        private val ended = AtomicBoolean()
        fun finish(outcome: RuntimePhaseOutcome) {
            val start = started ?: return
            if (ended.compareAndSet(false, true)) record(context, phase, SystemClock.elapsedRealtime() - start, outcome, runId)
        }
    }

    fun outcome(error: Throwable): RuntimePhaseOutcome = when (error) {
        is TimeoutCancellationException -> RuntimePhaseOutcome.TIMED_OUT
        is CancellationException, is AgentRunCancelledException -> RuntimePhaseOutcome.CANCELLED
        else -> RuntimePhaseOutcome.FAILURE
    }

    suspend fun <T> measure(context: Context?, phase: RuntimePhase, block: suspend () -> T): T {
        val timer = Timer(context, phase)
        try {
            return block().also { timer.finish(RuntimePhaseOutcome.SUCCESS) }
        } catch (error: Exception) {
            timer.finish(outcome(error))
            throw error
        }
    }
}

internal fun summarizeRuntimePhases(samples: List<RuntimePhaseSample>): List<RuntimePhaseSummary> =
    RuntimePhaseSummarizer.summarize(samples.map { sample ->
        RuntimePhaseMetricSample(sample.phase, sample.completedAt, sample.elapsedMs, sample.outcome)
    })
