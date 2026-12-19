package io.github.mangi.nexo.agent.runtime

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "local_model_metric_samples",
    indices = [
        Index(value = ["modelId", "completedAt"]),
        Index(value = ["runId", "completedAt"]),
        Index(value = ["completedAt"]),
    ],
)
data class LocalModelMetricEntity(
    @PrimaryKey val sampleId: String,
    val runId: String,
    val requestId: String,
    val providerId: String,
    val modelId: String,
    val modelFormat: String,
    val backend: String,
    val backendDetail: String?,
    val loadMs: Long?,
    val firstTokenMs: Long?,
    val promptTokens: Int?,
    val generatedTokens: Int?,
    val tokensPerSecond: Double?,
    val promptCacheHitTokens: Int?,
    val promptCacheReusedTokens: Int?,
    val kvCacheUsedTokens: Int?,
    val kvCacheCapacityTokens: Int?,
    val contextWindow: Int?,
    val prefillMs: Long?,
    val decodeMs: Long?,
    val totalMs: Long?,
    val finishReason: String?,
    val failureCode: String?,
    val startedAt: Long,
    val completedAt: Long,
    val observedFirstTokenMs: Long? = null,
    val engineFirstTokenMs: Long? = null,
    val decodeRateSource: String? = null,
)

data class LocalModelMetricAggregateRow(
    val sampleCount: Long,
    val averageLoadMs: Double?,
    val averageFirstTokenMs: Double?,
    val averageTokensPerSecond: Double?,
    val totalPromptTokens: Long?,
    val totalGeneratedTokens: Long?,
    val totalCacheHitTokens: Long?,
    val totalKvUsedTokens: Long?,
    val totalKvCapacityTokens: Long?,
)

/** Shared writes keep run checkpoints and their hardware samples in one Room transaction. */
interface LocalMetricWrites {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun put(sample: LocalModelMetricEntity)

    @Query("""
        DELETE FROM local_model_metric_samples
        WHERE sampleId NOT IN (
            SELECT sampleId FROM local_model_metric_samples
            ORDER BY completedAt DESC LIMIT :keep
        )
    """)
    fun pruneLocalSamples(keep: Int)
}

@Dao
interface LocalModelMetricsDao : LocalMetricWrites {

    @Query("""
        SELECT * FROM local_model_metric_samples
        WHERE (:modelId IS NULL OR modelId = :modelId)
        ORDER BY completedAt DESC LIMIT :limit
    """)
    fun samplesFlow(modelId: String?, limit: Int): Flow<List<LocalModelMetricEntity>>

    @Query("""
        SELECT * FROM local_model_metric_samples
        WHERE runId IN (:runIds)
        ORDER BY completedAt DESC
    """)
    fun samplesForRunsFlow(runIds: List<String>): Flow<List<LocalModelMetricEntity>>

    // The engine model ID can differ from the model on the provider request. Older samples
    // may have no ledger row. Only use their own identifiers when the ledger lacks them.
    @Query("""
        WITH matched AS (
            SELECT s.sampleId, s.completedAt, s.tokensPerSecond, s.firstTokenMs, s.loadMs,
                   s.promptTokens, s.prefillMs, s.promptCacheHitTokens
            FROM local_model_metric_samples s
            LEFT JOIN metric_requests r ON r.recordId = s.runId AND r.requestId = s.requestId
            WHERE s.runId IN (:runIds)
              AND (:provider IS NULL OR COALESCE(NULLIF(r.providerId, ''), s.providerId) = :provider)
              AND (:model IS NULL OR
                  COALESCE(NULLIF(r.providerId, ''), s.providerId) || ':' ||
                  COALESCE(NULLIF(r.modelId, ''), s.modelId) = :model)
        ), totals AS (
            SELECT COUNT(*) AS sampleCount,
                SUM(CASE WHEN tokensPerSecond > 0 THEN tokensPerSecond END) AS decodeSum,
                COUNT(CASE WHEN tokensPerSecond > 0 THEN 1 END) AS decodeCount,
                SUM(CASE WHEN firstTokenMs >= 0 THEN firstTokenMs * 1.0 END) AS firstSum,
                COUNT(CASE WHEN firstTokenMs >= 0 THEN 1 END) AS firstCount,
                SUM(CASE WHEN loadMs > 0 THEN loadMs * 1.0 END) AS loadSum,
                COUNT(CASE WHEN loadMs > 0 THEN 1 END) AS loadCount,
                SUM(CASE WHEN promptTokens > 0 AND prefillMs > 0 THEN promptTokens * 1000.0 / prefillMs END) AS prefillSum,
                COUNT(CASE WHEN promptTokens > 0 AND prefillMs > 0 THEN 1 END) AS prefillCount,
                SUM(CASE WHEN promptTokens > 0 AND promptCacheHitTokens >= 0
                    THEN MIN(100.0, promptCacheHitTokens * 100.0 / promptTokens) END) AS hitSum,
                COUNT(CASE WHEN promptTokens > 0 AND promptCacheHitTokens >= 0 THEN 1 END) AS hitCount
            FROM matched
        )
        SELECT s.*, totals.* FROM local_model_metric_samples s CROSS JOIN totals
        WHERE s.sampleId IN (SELECT sampleId FROM matched ORDER BY completedAt DESC, sampleId DESC LIMIT 4)
        ORDER BY s.completedAt DESC, s.sampleId DESC
    """)
    fun hardwareFlow(runIds: List<String>, provider: String?, model: String?): Flow<List<HardwareRow>>

    @Query("""
        SELECT COUNT(*) AS sampleCount,
               AVG(loadMs) AS averageLoadMs,
               AVG(firstTokenMs) AS averageFirstTokenMs,
               AVG(tokensPerSecond) AS averageTokensPerSecond,
               SUM(promptTokens) AS totalPromptTokens,
               SUM(generatedTokens) AS totalGeneratedTokens,
               SUM(promptCacheHitTokens) AS totalCacheHitTokens,
               SUM(kvCacheUsedTokens) AS totalKvUsedTokens,
               SUM(kvCacheCapacityTokens) AS totalKvCapacityTokens
        FROM local_model_metric_samples
        WHERE (:modelId IS NULL OR modelId = :modelId)
    """)
    fun aggregateFlow(modelId: String?): Flow<LocalModelMetricAggregateRow?>

    @Query("DELETE FROM local_model_metric_samples") fun clear()
}
