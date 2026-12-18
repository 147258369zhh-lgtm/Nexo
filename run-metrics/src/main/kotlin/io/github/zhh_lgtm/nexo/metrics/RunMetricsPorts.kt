package io.github.zhh_lgtm.nexo.metrics

import kotlinx.coroutines.flow.Flow

/** Consumers observe read models; the Room adapter and writer are not part of this contract. */
interface RunMetricsQueries {
    fun records(): Flow<List<MetricRun>>
    fun overview(): Flow<List<MetricOverview>>
    fun detail(recordId: String): Flow<MetricDetail?>
    fun requestTimingSummaries(): Flow<List<AgentRequestTimingSummary>>
    fun modelRequestSamples(): Flow<List<ModelRequestSample>>
    fun subjectOverview(type: String, id: String): Flow<List<MetricOverview>>
    fun subjectRequestTimingSummaries(type: String, id: String): Flow<List<AgentRequestTimingSummary>>
    fun candidateReliability(): Flow<Map<AgentCandidateReliabilityKey, AgentCandidateReliabilityStats>>
}

/** Runtime publishes immutable checkpoints without knowing how or where they are stored. */
fun interface RunMetricsIngest {
    fun record(snapshot: AgentRunTelemetrySnapshot)
}

/** Current price policy is supplied by the host; recorded runs keep their immutable captured rates. */
interface RunMetricsPrices {
    fun observe(): Flow<List<MetricPrice>>
    fun resolve(providerId: String, modelId: String): AgentTokenPrice?
    suspend fun save(providerId: String, modelId: String, price: AgentTokenPrice)
    suspend fun remove(providerId: String, modelId: String)
}

data class MetricPrice(val providerId: String, val modelId: String, val price: AgentTokenPrice)

data class PriceModel(val provider: String, val model: String, val name: String, val providerName: String)
