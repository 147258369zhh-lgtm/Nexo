package io.github.mangi.nexo.agent.runtime

import kotlinx.coroutines.flow.combine
import io.github.zhh_lgtm.nexo.metrics.AgentMetricRequest
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeBackend
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeMetrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.security.MessageDigest

data class LocalModelMetricSample(
    val runId: String,
    val requestId: String,
    val providerId: String,
    val metrics: LocalRuntimeMetrics,
)

data class LocalModelMetricSummary(
    val sampleCount: Long,
    val averageLoadMs: Double?,
    val averageFirstTokenMs: Double?,
    val averageTokensPerSecond: Double?,
    val promptCacheHitRate: Double?,
    val kvCacheUsageRate: Double?,
    val totalPromptTokens: Long?,
    val totalGeneratedTokens: Long?,
)

/** Room-backed local-model metrics. The app supplies its database-owned DAO. */
class LocalModelMetricsPersistence(
    private val dao: LocalModelMetricsDao,
) {
    fun record(sample: LocalModelMetricSample) {
        dao.put(sample.toEntity())
        dao.prune(MAX_SAMPLES)
    }

    fun samples(
        modelId: String? = null,
        limit: Int = 500,
    ): Flow<List<LocalModelMetricSample>> = dao
        .samplesFlow(modelId?.take(256), limit.coerceIn(1, MAX_SAMPLES))
        .map { rows -> rows.map(LocalModelMetricEntity::toSample) }
        .flowOn(Dispatchers.IO)

    fun samplesForRuns(runIds: List<String>): Flow<List<LocalModelMetricSample>> =
        batches(runIds, dao::samplesForRunsFlow) { rows ->
            rows.flatten().sortedByDescending { it.completedAt }.map(LocalModelMetricEntity::toSample)
        }

    fun hardwareHistory(runIds: Collection<String>, provider: String?, model: String?): Flow<HardwareHistory> =
        batches(runIds, { dao.hardwareFlow(it, provider, model) }) { rows ->
            hardwareHistoryFromRows(rows)
        }

    // Stay below SQLite's variable limit. Each batch contributes at most four detail rows
    // to the overview. Totals are weighted by each metric's own number of valid samples.
    private fun <T, R> batches(
        ids: Collection<String>,
        query: (List<String>) -> Flow<List<T>>,
        merge: (List<List<T>>) -> R,
    ): Flow<R> {
        if (ids.isEmpty()) return flowOf(merge(emptyList()))
        val flows = ids.distinct().chunked(500).map(query)
        return combine(flows) { merge(it.toList()) }.flowOn(Dispatchers.IO)
    }

    fun summary(modelId: String? = null): Flow<LocalModelMetricSummary?> =
        dao.aggregateFlow(modelId?.take(256))
            .map { row -> row?.toSummary() }
            .flowOn(Dispatchers.IO)

    suspend fun clear() = withContext(Dispatchers.IO) { dao.clear() }

    fun recordSnapshot(recordId: String, request: AgentMetricRequest) {
        val metrics = request.localRuntime ?: return
        record(
            LocalModelMetricSample(
                runId = recordId,
                requestId = request.requestId,
                providerId = request.providerId,
                metrics = metrics,
            ),
        )
    }

    companion object {
        private const val MAX_SAMPLES = 50_000

        fun sampleId(runId: String, requestId: String): String = localModelMetricSampleId(runId, requestId)
    }
}

fun localModelMetricSampleId(runId: String, requestId: String): String =
    "sample-" + MessageDigest.getInstance("SHA-256")
        .digest("$runId\u0000$requestId".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

internal fun LocalModelMetricSample.toEntity() = LocalModelMetricEntity(
    sampleId = localModelMetricSampleId(runId, requestId),
    runId = runId,
    requestId = requestId,
    providerId = providerId,
    modelId = metrics.modelId,
    modelFormat = metrics.modelFormat,
    backend = metrics.backend.name,
    backendDetail = metrics.backendDetail,
    loadMs = metrics.loadMs,
    firstTokenMs = metrics.firstTokenMs,
    observedFirstTokenMs = metrics.observedFirstTokenMs,
    engineFirstTokenMs = metrics.engineFirstTokenMs,
    decodeRateSource = metrics.decodeRateSource,
    promptTokens = metrics.promptTokens,
    generatedTokens = metrics.generatedTokens,
    tokensPerSecond = metrics.tokensPerSecond,
    promptCacheHitTokens = metrics.promptCacheHitTokens,
    promptCacheReusedTokens = metrics.promptCacheReusedTokens,
    kvCacheUsedTokens = metrics.kvCacheUsedTokens,
    kvCacheCapacityTokens = metrics.kvCacheCapacityTokens,
    contextWindow = metrics.contextWindow,
    prefillMs = metrics.prefillMs,
    decodeMs = metrics.decodeMs,
    totalMs = metrics.totalMs,
    finishReason = metrics.finishReason,
    failureCode = metrics.failureCode,
    startedAt = metrics.startedAt,
    completedAt = metrics.completedAt,
)

internal fun LocalModelMetricEntity.toSample() = LocalModelMetricSample(
    runId = runId,
    requestId = requestId,
    providerId = providerId,
    metrics = LocalRuntimeMetrics(
        backend = runCatching { LocalRuntimeBackend.valueOf(backend) }
            .getOrDefault(LocalRuntimeBackend.UNKNOWN),
        modelFormat = modelFormat,
        modelId = modelId,
        backendDetail = backendDetail,
        loadMs = loadMs,
        firstTokenMs = firstTokenMs,
        observedFirstTokenMs = observedFirstTokenMs,
        engineFirstTokenMs = engineFirstTokenMs,
        decodeRateSource = decodeRateSource,
        promptTokens = promptTokens,
        generatedTokens = generatedTokens,
        tokensPerSecond = tokensPerSecond,
        promptCacheHitTokens = promptCacheHitTokens,
        promptCacheReusedTokens = promptCacheReusedTokens,
        kvCacheUsedTokens = kvCacheUsedTokens,
        kvCacheCapacityTokens = kvCacheCapacityTokens,
        contextWindow = contextWindow,
        prefillMs = prefillMs,
        decodeMs = decodeMs,
        totalMs = totalMs,
        finishReason = finishReason,
        failureCode = failureCode,
        startedAt = startedAt,
        completedAt = completedAt,
    ),
)

internal fun LocalModelMetricAggregateRow.toSummary() = LocalModelMetricSummary(
    sampleCount = sampleCount,
    averageLoadMs = averageLoadMs,
    averageFirstTokenMs = averageFirstTokenMs,
    averageTokensPerSecond = averageTokensPerSecond,
    promptCacheHitRate = ratio(totalCacheHitTokens, totalPromptTokens),
    kvCacheUsageRate = ratio(totalKvUsedTokens, totalKvCapacityTokens),
    totalPromptTokens = totalPromptTokens,
    totalGeneratedTokens = totalGeneratedTokens,
)

private fun ratio(numerator: Long?, denominator: Long?): Double? {
    val n = numerator?.takeIf { it >= 0L } ?: return null
    val d = denominator?.takeIf { it > 0L } ?: return null
    return (n.toDouble() / d.toDouble()).coerceIn(0.0, 1.0)
}
