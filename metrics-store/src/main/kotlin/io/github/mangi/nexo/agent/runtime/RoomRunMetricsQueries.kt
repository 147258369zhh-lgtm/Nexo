package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.RuntimePhaseSummary
import io.github.zhh_lgtm.nexo.metrics.MetricBudgetSpend
import java.time.LocalDate
import io.github.zhh_lgtm.nexo.metrics.AgentCandidateReliability
import io.github.zhh_lgtm.nexo.metrics.AgentCandidateReliabilityKey
import io.github.zhh_lgtm.nexo.metrics.AgentCandidateReliabilityStats
import io.github.zhh_lgtm.nexo.metrics.AgentCandidateRequestSample
import io.github.zhh_lgtm.nexo.metrics.RunMetricsQueries
import io.github.zhh_lgtm.nexo.metrics.RuntimePhaseMetricSample
import io.github.zhh_lgtm.nexo.metrics.RuntimePhaseSummarizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/** Resolve the database on collection, including after backup/restore has reopened it. */
class RoomRunMetricsQueries(
    private val dao: () -> AgentMetricsDao,
    private val withHistory: () -> AgentMetricsDao,
    private val initialize: () -> Unit,
) : RunMetricsQueries {
    private fun <T> observe(
        source: () -> AgentMetricsDao = withHistory,
        query: AgentMetricsDao.() -> Flow<T>,
    ) = flow { emitAll(source().query()) }.flowOn(Dispatchers.IO)

    override fun records() = observe {
        recordsFlow().map { rows -> rows.map { it.toMetricsView() } }
    }

    override fun overview() = observe {
        overviewFlow().map { rows -> rows.map { it.toMetricsView() } }
    }

    override fun detail(recordId: String) = observe {
        // Android 16/17 can return empty @Relation request lists. Observe the ledger separately.
        combine(detailFlow(recordId), requestsFlow(recordId)) { detail, requests ->
            detail?.copy(requests = requests)?.toMetricsView()
        }
    }

    override fun requestTimingSummaries() = observe({
        initialize()
        dao()
    }) { requestTimingSummariesFlow() }

    override fun modelRequestSamples() = observe(dao) { modelRequestSamplesFlow() }

    private fun subject(type: String, id: String): AgentMetricsDao {
        require(type in setOf("conversation", "meeting") && id.isNotBlank())
        return withHistory()
    }

    override fun subjectOverview(type: String, id: String) = observe({ subject(type, id) }) {
        subjectOverviewFlow(type, id).map { rows -> rows.map { it.toMetricsView() } }
    }

    override fun subjectRequestTimingSummaries(type: String, id: String) = observe({ subject(type, id) }) {
        subjectRequestTimingSummariesFlow(type, id)
    }

    override fun candidateReliability(): Flow<Map<AgentCandidateReliabilityKey, AgentCandidateReliabilityStats>> {
        val since = AgentCandidateReliability.windowStart(System.currentTimeMillis(), AgentCandidateReliability.WINDOW_DAYS)
        return observe {
            terminalRequestsFlow(since, 20_000).map { rows ->
                AgentCandidateReliability.aggregate(rows.map { row ->
                    AgentCandidateRequestSample(row.providerId, row.modelId, row.startedAt, row.status,
                        row.totalMs, row.usage, row.price, row.priceCaptured)
                }, since)
            }
        }
    }

    fun dailyRollups() = observe { rollupsFlow() }

    fun budgetSpend(today: LocalDate, rate: (String) -> Double?) = dailyRollups().map { rows ->
        val day = today.toEpochDay()
        val month = today.withDayOfMonth(1).toEpochDay()
        MetricBudgetSpend(
            daily = rows.filter { it.dayEpoch == day }.costCny(rate),
            monthly = rows.filter { it.dayEpoch >= month }.costCny(rate),
        )
    }.flowOn(Dispatchers.IO)

    fun runtimePhases(start: Long, end: Long) = observe(dao) {
        phasesFlow(start, end).map(::summarizeRuntimePhases)
    }
}

fun summarizeRuntimePhases(samples: List<RuntimePhaseSample>): List<RuntimePhaseSummary> =
    RuntimePhaseSummarizer.summarize(samples.map { sample ->
        RuntimePhaseMetricSample(sample.phase, sample.completedAt, sample.elapsedMs, sample.outcome)
    })

private fun List<AgentMetricDailyRollupEntity>.costCny(rate: (String) -> Double?): Double {
    var total = 0.0
    for (row in this) {
        if (row.estimatedCostMicros <= 0L) continue
        val native = row.estimatedCostMicros / 1_000_000.0
        val currency = row.currency.ifBlank { "USD" }
        val multiplier = if (currency.equals("CNY", ignoreCase = true)) {
            1.0
        } else {
            rate(currency) ?: 7.2
        }
        total += native * multiplier
    }
    return total
}
