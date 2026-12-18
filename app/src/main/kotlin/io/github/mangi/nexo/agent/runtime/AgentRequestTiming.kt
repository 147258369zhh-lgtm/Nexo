package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.MetricRequestTiming
import io.github.zhh_lgtm.nexo.metrics.MetricRequestTimings
import io.github.zhh_lgtm.nexo.metrics.MetricTrace

internal typealias AgentRequestTiming = MetricRequestTiming

internal object AgentRequestTimings {
    fun from(trace: List<AgentMetricTraceEntity>): List<AgentRequestTiming> = MetricRequestTimings.from(
        trace.map { step ->
            MetricTrace(step.recordId, step.sequence, step.elapsedMs, step.kind, step.round, step.label, step.success)
        },
    )
}
