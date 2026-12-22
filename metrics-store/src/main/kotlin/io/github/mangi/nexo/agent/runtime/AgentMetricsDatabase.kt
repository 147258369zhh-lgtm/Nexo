package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.AgentRunTelemetrySnapshot
import io.github.zhh_lgtm.nexo.metrics.AgentRequestTimingSummary
import io.github.zhh_lgtm.nexo.metrics.AgentRequestUsage
import io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import io.github.zhh_lgtm.nexo.metrics.DatedRunMetrics
import io.github.zhh_lgtm.nexo.metrics.MeteredModel
import io.github.zhh_lgtm.nexo.metrics.ModelRequestSample
import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "metric_runtime_phases", indices = [Index("runId")])
data class RuntimePhaseSample(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val phase: String,
    val completedAt: Long,
    val elapsedMs: Long,
    val outcome: String,
    val runId: String? = null,
)


@Entity(
    tableName = "metric_runs",
    indices = [
        Index("updatedAt"),
        Index("source"),
        Index("status"),
        Index(value = ["roomId", "updatedAt"]),
        Index(value = ["conversationId", "roomId", "updatedAt"]),
        Index(value = ["status", "updatedAt"]),
    ],
)
data class AgentRunMetricsRecord(
    @PrimaryKey override val recordId: String,
    val runId: String, val ownerSession: String, val source: String, val operation: String,
    val conversationId: String, val roomId: String, val taskId: String, val projectId: String,
    override val startedAt: Long, val updatedAt: Long, val completedAt: Long?, val durationMs: Long,
    val status: String, val revision: Long, val omittedTraceSteps: Long,
    @Embedded(prefix = "usage_") override val metrics: AgentRunMetrics,
    val providerId: String = "", val modelId: String = "", val modelName: String = "",
    @ColumnInfo(defaultValue = "0") val rolledUp: Boolean = false,
) : DatedRunMetrics

@Entity(tableName = "metric_trace", primaryKeys = ["recordId", "sequence"], foreignKeys = [
    ForeignKey(entity = AgentRunMetricsRecord::class, parentColumns = ["recordId"], childColumns = ["recordId"], onDelete = ForeignKey.CASCADE),
])
data class AgentMetricTraceEntity(
    val recordId: String, val sequence: Long, val elapsedMs: Long, val kind: String,
    val round: Int?, val label: String, val success: Boolean?,
)

@Entity(tableName = "metric_models", primaryKeys = ["recordId", "index"], foreignKeys = [
    ForeignKey(entity = AgentRunMetricsRecord::class, parentColumns = ["recordId"], childColumns = ["recordId"], onDelete = ForeignKey.CASCADE),
])
data class AgentMetricModelEntity(
    override val recordId: String, val index: Int, val providerId: String, val modelId: String, val name: String,
    @Embedded(prefix = "usage_") override val metrics: AgentRunMetrics,
    @Embedded(prefix = "price_") override val price: AgentTokenPrice? = null,
    @ColumnInfo(defaultValue = "0") val priceCaptured: Boolean = false,
) : MeteredModel

@Entity(tableName = "metric_prices", primaryKeys = ["providerId", "modelId"])
data class AgentTokenPriceEntity(
    val providerId: String, val modelId: String,
    @Embedded(prefix = "price_") val price: AgentTokenPrice,
)

@Entity(tableName = "metric_children", primaryKeys = ["recordId", "scopeId"], foreignKeys = [
    ForeignKey(entity = AgentRunMetricsRecord::class, parentColumns = ["recordId"], childColumns = ["recordId"], onDelete = ForeignKey.CASCADE),
])
data class AgentMetricChildEntity(
    override val recordId: String, val scopeId: String, val parentScopeId: String, val index: Int, val kind: String,
    val parentRound: Int?, val toolCallId: String, val startedAt: Long, val completedAt: Long?,
    val durationMs: Long, val status: String, val revision: Long,
    val providerId: String, val modelId: String, val name: String,
    @Embedded(prefix = "usage_") override val metrics: AgentRunMetrics,
    @Embedded(prefix = "price_") override val price: AgentTokenPrice?,
    val priceCaptured: Boolean,
) : MeteredModel {
    fun asModel() = AgentMetricModelEntity(recordId, index, providerId, modelId, name, metrics, price, priceCaptured)
}

@Entity(
    tableName = "metric_requests",
    primaryKeys = ["recordId", "requestId"],
    indices = [
        Index("recordId"),
        Index("scopeId"),
        Index(value = ["status", "startedAt"]),
        Index(value = ["providerId", "modelId", "startedAt"]),
    ],
    foreignKeys = [
    ForeignKey(entity = AgentRunMetricsRecord::class, parentColumns = ["recordId"], childColumns = ["recordId"], onDelete = ForeignKey.CASCADE),
])
data class AgentMetricRequestEntity(
    val recordId: String,
    val requestId: String,
    val scopeId: String,
    val requestOrder: Long,
    val providerId: String,
    val modelId: String,
    val name: String,
    val round: Int?,
    val attempt: Int,
    val startedAt: Long,
    val startedElapsedMs: Long,
    val completedAt: Long?,
    val completedElapsedMs: Long?,
    val status: String,
    val httpCode: Int?,
    val failureCode: String,
    val responseMs: Long?,
    val firstTextMs: Long?,
    val totalMs: Long?,
    @Embedded(prefix = "usage_") val usage: AgentRequestUsage,
    @Embedded(prefix = "price_") val price: AgentTokenPrice?,
    val priceCaptured: Boolean,
)

@Entity(tableName = "metric_meta")
data class AgentMetricMetaEntity(@PrimaryKey val key: String, val value: String)

/**
 * Permanent daily aggregates populated atomically as runs complete, before the 200-run detail
 * table prunes old traces. Solves the 200-run retention cliff for 30d / 90d / All-time cost & activity.
 */
@Entity(
    tableName = "metric_daily_rollups",
    primaryKeys = ["dayEpoch", "source", "providerId", "modelId", "currency"],
    indices = [
        Index("dayEpoch"),
        Index(value = ["providerId", "modelId"]),
    ],
)
data class AgentMetricDailyRollupEntity(
    val dayEpoch: Long,
    val source: String,
    val providerId: String,
    val modelId: String,
    val modelName: String,
    val currency: String,
    val runCount: Long,
    val succeededCount: Long,
    val failedCount: Long,
    val inputTokens: Long,
    val outputTokens: Long,
    val reasoningTokens: Long,
    val cachedTokens: Long,
    /** Estimated cost in micro-units of [currency] (1_000_000 micros == 1.00 currency unit). */
    val estimatedCostMicros: Long,
    val durationMs: Long,
    val toolCalls: Long,
    val updatedAt: Long,
)

data class AgentMetricDetail(
    @Embedded val run: AgentRunMetricsRecord,
    @Relation(parentColumn = "recordId", entityColumn = "recordId") val trace: List<AgentMetricTraceEntity>,
    @Relation(parentColumn = "recordId", entityColumn = "recordId") val models: List<AgentMetricModelEntity>,
    @Relation(parentColumn = "recordId", entityColumn = "recordId") val children: List<AgentMetricChildEntity> = emptyList(),
    @Relation(parentColumn = "recordId", entityColumn = "recordId") val requests: List<AgentMetricRequestEntity> = emptyList(),
    @Relation(parentColumn = "recordId", entityColumn = "runId") val phases: List<RuntimePhaseSample> = emptyList(),
)

data class AgentMetricOverview(
    @Embedded val run: AgentRunMetricsRecord,
    @Relation(parentColumn = "recordId", entityColumn = "recordId") val models: List<AgentMetricModelEntity>,
    @Relation(parentColumn = "recordId", entityColumn = "recordId") val children: List<AgentMetricChildEntity>,
)

private const val BILLABLE_COLUMNS = "recordId, `index`, providerId, modelId, name, " +
    "usage_rounds, usage_toolCalls, usage_succeededTools, usage_failedTools, usage_unresolvedTools, " +
    "usage_inputTokens, usage_outputTokens, usage_reasoningTokens, usage_cachedTokens, usage_contextTokens, " +
    "usage_inputReportedRounds, usage_outputReportedRounds, usage_imageBytes, usage_requestAttempts, usage_retries, " +
    "usage_completedCompactions, usage_approvalRequests, usage_approvalsApproved, usage_approvalsRejected, " +
    "usage_approvalsTimedOut, usage_approvalsCancelled, usage_approvalsFailed, " +
    "usage_uncachedInputTokens, usage_cacheReadTokens, usage_cacheWriteTokens, " +
    "usage_billableOutputTokens, usage_billingReportedRounds, price_revision, price_currency, price_input, price_output, " +
    "price_cacheRead, price_cacheWrite, price_capturedAt, priceCaptured"

// Only pair tokens and time from the same successful request. The history contains
// first text, not first reasoning, so reasoning-heavy samples have no comparable window.
private const val TIMED_OUTPUT = "status = 'succeeded' AND usage_outputTokens > 0 " +
    "AND COALESCE(usage_reasoningTokens, 0) = 0 AND firstTextMs >= 0 AND totalMs > firstTextMs"
private const val REQUEST_TIMING_TOTALS =
    "SELECT recordId, providerId, modelId, COUNT(responseMs) AS responseSamples, COALESCE(SUM(responseMs),0) AS responseSumMs, " +
    "COUNT(firstTextMs) AS firstTextSamples, COALESCE(SUM(firstTextMs),0) AS firstTextSumMs, " +
    "COUNT(totalMs) AS durationSamples, COALESCE(SUM(totalMs),0) AS durationSumMs, " +
    "SUM(CASE WHEN $TIMED_OUTPUT THEN usage_outputTokens ELSE 0 END) AS timedOutputTokens, " +
    "SUM(CASE WHEN $TIMED_OUTPUT THEN totalMs - firstTextMs ELSE 0 END) AS outputWindowMs "

@Dao
interface AgentMetricsDao : LocalMetricWrites {
    @Transaction
    fun saveCheckpoint(snapshot: AgentRunTelemetrySnapshot, ownerSession: String, project: String): Boolean =
        persistCheckpoint(this, snapshot, ownerSession, project)

    @Transaction
    fun migrateLegacyHistory(raw: String?) {
        importLegacyHistory(this, raw)
    }

    @Transaction
    fun recoverInterrupted(ownerSession: String) {
        recoverInterruptedRuns(this, ownerSession)
    }

    @Transaction
    fun clearHistory() {
        clearCompleted()
        clearPhases()
        clearRollups()
    }

    @Transaction
    fun exportDetails(ids: List<String>): List<AgentMetricDetail> = ids.mapNotNull(::detail)

    @Query(REQUEST_TIMING_TOTALS +
        "FROM metric_requests GROUP BY recordId, providerId, modelId")
    fun requestTimingSummariesFlow(): Flow<List<AgentRequestTimingSummary>>
    // Compaction writes a synthetic start before provider admission; it isn't an HTTP/inference attempt.
    @Query("""
        SELECT r.recordId, r.providerId, r.modelId, r.name, r.startedAt, r.status,
               r.attempt, r.firstTextMs, r.totalMs, r.failureCode, r.httpCode
        FROM metric_requests AS r
        WHERE r.status IN ('succeeded', 'failed') AND r.providerId != '' AND r.modelId != ''
          AND NOT EXISTS (SELECT 1 FROM metric_children AS c
              WHERE c.recordId = r.recordId AND c.scopeId = r.scopeId AND c.kind = 'compaction')
    """)
    fun modelRequestSamplesFlow(): Flow<List<ModelRequestSample>>
    @Query(REQUEST_TIMING_TOTALS +
        "FROM metric_requests WHERE recordId IN (SELECT recordId FROM metric_runs WHERE " +
        "(:type = 'meeting' AND roomId = :subjectId) OR (:type = 'conversation' AND conversationId = :subjectId AND roomId = '')) " +
        "GROUP BY recordId, providerId, modelId")
    fun subjectRequestTimingSummariesFlow(type: String, subjectId: String): Flow<List<AgentRequestTimingSummary>>
    @Transaction @Query("SELECT * FROM metric_runs WHERE (:type = 'meeting' AND roomId = :subjectId) OR " +
        "(:type = 'conversation' AND conversationId = :subjectId AND roomId = '') ORDER BY updatedAt DESC, recordId ASC")
    fun subjectOverviewFlow(type: String, subjectId: String): Flow<List<AgentMetricOverview>>
    @Transaction @Query("SELECT * FROM metric_runs ORDER BY updatedAt DESC, recordId ASC") fun overviewFlow(): Flow<List<AgentMetricOverview>>
    @Query("SELECT * FROM metric_runs ORDER BY updatedAt DESC, recordId ASC") fun recordsFlow(): Flow<List<AgentRunMetricsRecord>>
    @Query("SELECT * FROM metric_runs ORDER BY updatedAt DESC, recordId ASC") fun records(): List<AgentRunMetricsRecord>
    @Query("SELECT * FROM metric_runs WHERE recordId = :id") fun record(id: String): AgentRunMetricsRecord?
    @Query("SELECT * FROM metric_runs WHERE ownerSession = :owner") fun runsOwnedBy(owner: String): List<AgentRunMetricsRecord>
    @Query("SELECT $BILLABLE_COLUMNS FROM metric_models UNION ALL SELECT $BILLABLE_COLUMNS FROM metric_children")
    fun modelsFlow(): Flow<List<AgentMetricModelEntity>>
    @Query("SELECT * FROM metric_prices ORDER BY providerId, modelId") fun pricesFlow(): Flow<List<AgentTokenPriceEntity>>
    @Query("SELECT * FROM metric_prices WHERE providerId = :provider AND modelId = :model") fun price(provider: String, model: String): AgentTokenPriceEntity?
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun putPrice(price: AgentTokenPriceEntity)
    @Query("DELETE FROM metric_prices WHERE providerId = :provider AND modelId = :model") fun deletePrice(provider: String, model: String)
    @Transaction @Query("SELECT * FROM metric_runs WHERE recordId = :id") fun detailFlow(id: String): Flow<AgentMetricDetail?>
    @Transaction @Query("SELECT * FROM metric_runs WHERE recordId = :id") fun detail(id: String): AgentMetricDetail?
    @Upsert fun putRun(run: AgentRunMetricsRecord)
    @Insert fun putTrace(trace: List<AgentMetricTraceEntity>)
    @Upsert fun putModels(models: List<AgentMetricModelEntity>)
    @Upsert fun putChildren(children: List<AgentMetricChildEntity>)
    @Upsert fun putRequests(requests: List<AgentMetricRequestEntity>)
    @Query("SELECT * FROM metric_children WHERE recordId = :id") fun children(id: String): List<AgentMetricChildEntity>
    @Query("SELECT * FROM metric_requests WHERE recordId = :id ORDER BY requestOrder, requestId") fun requests(id: String): List<AgentMetricRequestEntity>
    @Query("SELECT * FROM metric_requests WHERE recordId = :id ORDER BY requestOrder, requestId") fun requestsFlow(id: String): Flow<List<AgentMetricRequestEntity>>
    @Query("SELECT metric_requests.* FROM metric_requests INNER JOIN metric_runs ON metric_runs.recordId = metric_requests.recordId " +
        "WHERE metric_requests.status IN ('succeeded', 'failed') AND metric_requests.startedAt >= :since " +
        "AND metric_runs.updatedAt >= :since ORDER BY metric_requests.startedAt DESC LIMIT :limit")
    fun terminalRequestsFlow(since: Long, limit: Int): Flow<List<AgentMetricRequestEntity>>
    @Query("DELETE FROM metric_trace WHERE recordId = :id") fun clearTrace(id: String)
    @Query("DELETE FROM metric_models WHERE recordId = :id") fun clearModels(id: String)
    @Query("SELECT * FROM metric_runs WHERE status = 'running' AND ownerSession != :owner") fun abandonedRuns(owner: String): List<AgentRunMetricsRecord>
    @Query("SELECT value FROM metric_meta WHERE `key` = :key") fun meta(key: String): String?
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun putMeta(meta: AgentMetricMetaEntity)
    @Insert fun insertPhase(sample: RuntimePhaseSample)
    @Query("SELECT * FROM metric_runtime_phases WHERE completedAt >= :start AND completedAt < :end ORDER BY id DESC")
    fun phasesFlow(start: Long, end: Long): Flow<List<RuntimePhaseSample>>
    @Query("DELETE FROM metric_runtime_phases WHERE id NOT IN (SELECT id FROM metric_runtime_phases ORDER BY id DESC LIMIT :limit)")
    fun prunePhases(limit: Int)
    @Query("DELETE FROM metric_runtime_phases") fun clearPhases()
    @Query("SELECT * FROM metric_daily_rollups ORDER BY dayEpoch DESC") fun rollupsFlow(): Flow<List<AgentMetricDailyRollupEntity>>
    @Query("SELECT * FROM metric_daily_rollups WHERE dayEpoch = :dayEpoch AND source = :source AND providerId = :providerId AND modelId = :modelId AND currency = :currency")
    fun rollup(dayEpoch: Long, source: String, providerId: String, modelId: String, currency: String): AgentMetricDailyRollupEntity?
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun putRollup(rollup: AgentMetricDailyRollupEntity)
    @Query("DELETE FROM metric_daily_rollups") fun clearRollups()
    @Query("DELETE FROM metric_runs WHERE status != 'running'") fun clearCompleted()
    @Query("DELETE FROM metric_runs WHERE status != 'running' AND recordId NOT IN (SELECT recordId FROM metric_runs WHERE status != 'running' ORDER BY updatedAt DESC, recordId ASC LIMIT :limit)") fun prune(limit: Int)
}
