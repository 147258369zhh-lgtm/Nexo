package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.storage.NexoMetricsDatabase
import android.content.Context
import kotlinx.coroutines.flow.Flow

object LocalModelMetricsStore {
    private fun persistence(context: Context) = LocalModelMetricsPersistence(NexoMetricsDatabase.get(context).localModelMetricsDao())

    fun record(context: Context, sample: LocalModelMetricSample) = persistence(context).record(sample)

    fun samples(
        context: Context,
        modelId: String? = null,
        limit: Int = 500,
    ): Flow<List<LocalModelMetricSample>> = persistence(context).samples(modelId, limit)

    fun samplesForRuns(context: Context, runIds: List<String>): Flow<List<LocalModelMetricSample>> =
        persistence(context).samplesForRuns(runIds)

    fun hardwareHistory(context: Context, ids: Set<String>, provider: String?, model: String?) =
        persistence(context).hardwareHistory(ids, provider, model)

    fun summary(context: Context, modelId: String? = null): Flow<LocalModelMetricSummary?> =
        persistence(context).summary(modelId)

    suspend fun clear(context: Context) = persistence(context).clear()
}
