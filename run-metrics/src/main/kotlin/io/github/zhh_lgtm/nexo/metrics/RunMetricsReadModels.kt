package io.github.zhh_lgtm.nexo.metrics

/** The only fields time-series calculations need from a run. */
interface DatedRunMetrics {
    val recordId: String
    val startedAt: Long
    val metrics: AgentRunMetrics
}

interface MeteredModel {
    val recordId: String
    val metrics: AgentRunMetrics
    val price: AgentTokenPrice?
}

data class MetricRun(
    override val recordId: String,
    val runId: String, val ownerSession: String, val source: String, val operation: String,
    val conversationId: String, val roomId: String, val taskId: String, val projectId: String,
    override val startedAt: Long, val updatedAt: Long, val completedAt: Long?, val durationMs: Long,
    val status: String, val revision: Long, val omittedTraceSteps: Long,
    override val metrics: AgentRunMetrics,
    val providerId: String = "", val modelId: String = "", val modelName: String = "",
) : DatedRunMetrics

data class MetricTrace(
    val recordId: String, val sequence: Long, val elapsedMs: Long, val kind: String,
    val round: Int?, val label: String, val success: Boolean?,
)

data class MetricModel(
    override val recordId: String, val index: Int, val providerId: String, val modelId: String, val name: String,
    override val metrics: AgentRunMetrics,
    override val price: AgentTokenPrice? = null,
    val priceCaptured: Boolean = false,
) : MeteredModel

data class MetricChild(
    override val recordId: String, val scopeId: String, val parentScopeId: String, val index: Int, val kind: String,
    val parentRound: Int?, val toolCallId: String, val startedAt: Long, val completedAt: Long?,
    val durationMs: Long, val status: String, val revision: Long,
    val providerId: String, val modelId: String, val name: String,
    override val metrics: AgentRunMetrics,
    override val price: AgentTokenPrice?,
    val priceCaptured: Boolean,
) : MeteredModel {
    fun asModel() = MetricModel(recordId, index, providerId, modelId, name, metrics, price, priceCaptured)
}

data class MetricRequest(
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
    val usage: AgentRequestUsage,
    val price: AgentTokenPrice?,
    val priceCaptured: Boolean,
    val localRuntime: LocalRuntimeMetrics? = null,
)

data class MetricPhase(val phase: String, val completedAt: Long, val elapsedMs: Long, val outcome: String)

data class MetricDetail(
    val run: MetricRun,
    val trace: List<MetricTrace>,
    val models: List<MetricModel>,
    val children: List<MetricChild> = emptyList(),
    val requests: List<MetricRequest> = emptyList(),
    val phases: List<MetricPhase> = emptyList(),
)

data class AgentRequestTimingSummary(
    val recordId: String,
    val providerId: String, val modelId: String,
    val responseSamples: Long, val responseSumMs: Long,
    val firstTextSamples: Long, val firstTextSumMs: Long,
    val durationSamples: Long, val durationSumMs: Long,
    val timedOutputTokens: Long, val outputWindowMs: Long,
)

data class MetricOverview(
    val run: MetricRun,
    val models: List<MetricModel>,
    val children: List<MetricChild>,
)
