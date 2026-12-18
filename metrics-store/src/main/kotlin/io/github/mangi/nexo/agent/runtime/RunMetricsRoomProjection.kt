package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.MetricChild
import io.github.zhh_lgtm.nexo.metrics.MetricDetail
import io.github.zhh_lgtm.nexo.metrics.MetricModel
import io.github.zhh_lgtm.nexo.metrics.MetricOverview
import io.github.zhh_lgtm.nexo.metrics.MetricRequest
import io.github.zhh_lgtm.nexo.metrics.MetricRun
import io.github.zhh_lgtm.nexo.metrics.MetricTrace

fun AgentRunMetricsRecord.toMetricsView(): MetricRun = MetricRun(
    recordId = recordId,
    runId = runId,
    ownerSession = ownerSession,
    source = source,
    operation = operation,
    conversationId = conversationId,
    roomId = roomId,
    taskId = taskId,
    projectId = projectId,
    startedAt = startedAt,
    updatedAt = updatedAt,
    completedAt = completedAt,
    durationMs = durationMs,
    status = status,
    revision = revision,
    omittedTraceSteps = omittedTraceSteps,
    metrics = metrics,
    providerId = providerId,
    modelId = modelId,
    modelName = modelName,
)

fun AgentMetricTraceEntity.toMetricsView(): MetricTrace = MetricTrace(
    recordId = recordId,
    sequence = sequence,
    elapsedMs = elapsedMs,
    kind = kind,
    round = round,
    label = label,
    success = success,
)

fun AgentMetricModelEntity.toMetricsView(): MetricModel = MetricModel(
    recordId = recordId,
    index = index,
    providerId = providerId,
    modelId = modelId,
    name = name,
    metrics = metrics,
    price = price,
    priceCaptured = priceCaptured,
)

fun AgentMetricChildEntity.toMetricsView(): MetricChild = MetricChild(
    recordId = recordId,
    scopeId = scopeId,
    parentScopeId = parentScopeId,
    index = index,
    kind = kind,
    parentRound = parentRound,
    toolCallId = toolCallId,
    startedAt = startedAt,
    completedAt = completedAt,
    durationMs = durationMs,
    status = status,
    revision = revision,
    providerId = providerId,
    modelId = modelId,
    name = name,
    metrics = metrics,
    price = price,
    priceCaptured = priceCaptured,
)

fun AgentMetricRequestEntity.toMetricsView(): MetricRequest = MetricRequest(
    recordId = recordId,
    requestId = requestId,
    scopeId = scopeId,
    requestOrder = requestOrder,
    providerId = providerId,
    modelId = modelId,
    name = name,
    round = round,
    attempt = attempt,
    startedAt = startedAt,
    startedElapsedMs = startedElapsedMs,
    completedAt = completedAt,
    completedElapsedMs = completedElapsedMs,
    status = status,
    httpCode = httpCode,
    failureCode = failureCode,
    responseMs = responseMs,
    firstTextMs = firstTextMs,
    totalMs = totalMs,
    usage = usage,
    price = price,
    priceCaptured = priceCaptured,
)

fun AgentMetricDetail.toMetricsView(): MetricDetail = MetricDetail(
    run = run.toMetricsView(),
    trace = trace.map { it.toMetricsView() },
    models = models.map { it.toMetricsView() },
    children = children.map { it.toMetricsView() },
    requests = requests.map { it.toMetricsView() },
    phases = phases.sortedBy { it.id }.map {
        io.github.zhh_lgtm.nexo.metrics.MetricPhase(it.phase, it.completedAt, it.elapsedMs, it.outcome)
    },
)

fun AgentMetricOverview.toMetricsView(): MetricOverview = MetricOverview(
    run = run.toMetricsView(),
    models = models.map { it.toMetricsView() },
    children = children.map { it.toMetricsView() },
)
