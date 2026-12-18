package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.zhh_lgtm.nexo.metrics.AgentMetricRequest
import kotlinx.coroutines.flow.Flow

/** App-facing API retained while the Room implementation lives in `:metrics-store`. */
internal interface LocalModelMetricsRepository {
    fun record(context: Context, sample: LocalModelMetricSample)
    fun samples(context: Context, modelId: String? = null, limit: Int = 500): Flow<List<LocalModelMetricSample>>
    fun samplesForRuns(context: Context, runIds: List<String>): Flow<List<LocalModelMetricSample>>
    fun summary(context: Context, modelId: String? = null): Flow<LocalModelMetricSummary?>
    suspend fun clear(context: Context)
}

internal object LocalModelMetricsStore : LocalModelMetricsRepository {
    private fun persistence(context: Context) = LocalModelMetricsPersistence(LocalModelMetricsDatabase.get(context).dao())

    override fun record(context: Context, sample: LocalModelMetricSample) = persistence(context).record(sample)

    override fun samples(
        context: Context,
        modelId: String?,
        limit: Int,
    ): Flow<List<LocalModelMetricSample>> = persistence(context).samples(modelId, limit)

    override fun samplesForRuns(context: Context, runIds: List<String>): Flow<List<LocalModelMetricSample>> =
        persistence(context).samplesForRuns(runIds)

    fun hardwareHistory(context: Context, ids: Set<String>, provider: String?, model: String?) =
        persistence(context).hardwareHistory(ids, provider, model)

    override fun summary(context: Context, modelId: String?): Flow<LocalModelMetricSummary?> =
        persistence(context).summary(modelId)

    override suspend fun clear(context: Context) = persistence(context).clear()

    internal fun recordSnapshot(context: Context, recordId: String, request: AgentMetricRequest) =
        persistence(context).recordSnapshot(recordId, request)

    internal fun sampleId(runId: String, requestId: String): String =
        LocalModelMetricsPersistence.sampleId(runId, requestId)
}
