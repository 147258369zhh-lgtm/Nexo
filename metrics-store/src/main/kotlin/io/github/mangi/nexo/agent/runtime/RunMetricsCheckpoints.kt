package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.AgentMetricStatus
import io.github.zhh_lgtm.nexo.metrics.AgentMetricsTime
import io.github.zhh_lgtm.nexo.metrics.AgentRunTelemetrySnapshot
import io.github.zhh_lgtm.nexo.metrics.MAX_RUN_TRACE_STEPS
import io.github.zhh_lgtm.nexo.metrics.MetricRequestLedger

const val MAX_COMPLETED_METRIC_RUNS = 200

// Called inside the DAO transaction. Revisions are comparable only within an owner session.
internal fun persistCheckpoint(
    dao: AgentMetricsDao,
    snapshot: AgentRunTelemetrySnapshot,
    ownerSession: String,
    project: String,
): Boolean {
    val id = snapshot.recordId
    val current = dao.record(id)
    if (current != null && current.status != AgentMetricStatus.RUNNING && current.status != AgentMetricStatus.LEGACY) return false
    if (current != null && current.ownerSession == ownerSession && current.revision >= snapshot.revision) return false
    val terminal = snapshot.status != AgentMetricStatus.RUNNING && snapshot.status != AgentMetricStatus.LEGACY
    val alreadyRolledUp = current?.rolledUp == true
    val shouldRollup = terminal && !alreadyRolledUp
    dao.putRun(AgentRunMetricsRecord(
        id, snapshot.runId, ownerSession, snapshot.source, snapshot.operation,
        snapshot.conversationId, snapshot.roomId, snapshot.taskId, current?.projectId ?: project,
        snapshot.startedAt, snapshot.updatedAt, snapshot.completedAt, snapshot.durationMs,
        snapshot.status, snapshot.revision, snapshot.omittedTraceSteps, snapshot.metrics,
        snapshot.models.firstOrNull()?.providerId.orEmpty(), snapshot.models.firstOrNull()?.modelId.orEmpty(),
        snapshot.models.firstOrNull()?.name.orEmpty(),
        rolledUp = alreadyRolledUp || shouldRollup,
    ))
    if (shouldRollup) {
        accumulateDailyRollup(dao, snapshot)
    }
    dao.clearTrace(id)
    dao.putTrace(snapshot.trace.takeLast(MAX_RUN_TRACE_STEPS).map {
        AgentMetricTraceEntity(id, it.sequence, it.elapsedMs, it.kind, it.round, it.label, it.success)
    })
    dao.clearModels(id)
    dao.putModels(snapshot.models.take(8).map {
        AgentMetricModelEntity(id, it.index, it.providerId, it.modelId, it.name, it.metrics, it.price, it.priceCaptured)
    })
    val knownChildren = dao.children(id).associateBy { it.scopeId }
    dao.putChildren(snapshot.children.filter { (knownChildren[it.scopeId]?.revision ?: 0) < it.revision }.map {
        AgentMetricChildEntity(id, it.scopeId, it.parentScopeId, it.index, it.kind, it.parentRound, it.toolCallId,
            it.startedAt, it.completedAt, it.durationMs, it.status, it.revision,
            it.providerId, it.modelId, it.name, it.metrics, it.price, it.priceCaptured)
    })
    val requests = snapshot.requests.take(MetricRequestLedger.MAX_REQUESTS_PER_SCOPE * 8)
    dao.putRequests(requests.map { request ->
        AgentMetricRequestEntity(
            id, request.requestId, request.scopeId, request.order,
            request.providerId, request.modelId, request.name, request.round, request.attempt,
            request.startedAt, request.startedElapsedMs, request.completedAt, request.completedElapsedMs,
            request.status, request.httpCode, request.failureCode, request.responseMs, request.firstTextMs,
            request.totalMs, request.usage, request.price, request.priceCaptured,
        )
    })
    // Hardware history outlives pruned runs. A rejected checkpoint must never rewrite those samples.
    var hasLocalSamples = false
    for (request in requests) {
        val runtime = request.localRuntime ?: continue
        dao.put(LocalModelMetricSample(id, request.requestId, request.providerId, runtime).toEntity())
        hasLocalSamples = true
    }
    if (hasLocalSamples) dao.pruneLocalSamples(LocalModelMetricsPersistence.MAX_SAMPLES)
    dao.prune(MAX_COMPLETED_METRIC_RUNS)
    return true
}

internal fun recoverInterruptedRuns(dao: AgentMetricsDao, ownerSession: String) {
    dao.abandonedRuns(ownerSession).forEach { record ->
        val detail = dao.detail(record.recordId) ?: return@forEach
        val steps = detail.trace.sortedBy { it.sequence }
        val interrupted = AgentMetricTraceEntity(record.recordId, (steps.lastOrNull()?.sequence ?: -1) + 1,
            record.durationMs, AgentMetricStatus.INTERRUPTED, null, "", null)
        val retained = (steps + interrupted).takeLast(MAX_RUN_TRACE_STEPS)
        dao.putRun(record.copy(status = AgentMetricStatus.INTERRUPTED, completedAt = record.updatedAt,
            omittedTraceSteps = record.omittedTraceSteps + steps.size + 1 - retained.size))
        dao.clearTrace(record.recordId)
        dao.putTrace(retained)
        dao.putChildren(detail.children.filter { it.status == AgentMetricStatus.RUNNING }.map {
            it.copy(status = AgentMetricStatus.INTERRUPTED, completedAt = record.updatedAt.coerceAtLeast(it.startedAt), revision = it.revision + 1)
        })
        dao.putRequests(dao.requests(record.recordId).filter { it.status == AgentMetricStatus.RUNNING }.map {
            it.copy(
                status = AgentMetricStatus.INTERRUPTED,
                completedAt = record.updatedAt.coerceAtLeast(it.startedAt),
                completedElapsedMs = record.durationMs,
                totalMs = (record.durationMs - it.startedElapsedMs).coerceAtLeast(0L),
                failureCode = "process_interrupted",
            )
        })
    }
    dao.prune(MAX_COMPLETED_METRIC_RUNS)
}

private fun accumulateDailyRollup(dao: AgentMetricsDao, snapshot: AgentRunTelemetrySnapshot) {
    val timestamp = AgentMetricsTime.known(snapshot.startedAt)
        ?: AgentMetricsTime.known(snapshot.completedAt)
        ?: AgentMetricsTime.known(snapshot.updatedAt)
        ?: return
    val dayEpoch = java.time.Instant.ofEpochMilli(timestamp)
        .atZone(java.time.ZoneId.systemDefault())
        .toLocalDate()
        .toEpochDay()
    val succeeded = if (snapshot.status == AgentMetricStatus.SUCCEEDED) 1L else 0L
    val failed = if (snapshot.status == AgentMetricStatus.FAILED) 1L else 0L
    val entries = snapshot.models.take(8)
    if (entries.isEmpty()) {
        upsertDailyRollupRow(
            dao = dao,
            dayEpoch = dayEpoch,
            source = snapshot.source,
            providerId = "",
            modelId = "",
            modelName = "",
            currency = "",
            runDelta = 1L,
            succeededDelta = succeeded,
            failedDelta = failed,
            inputDelta = snapshot.metrics.inputTokens ?: 0L,
            outputDelta = snapshot.metrics.outputTokens ?: 0L,
            reasoningDelta = snapshot.metrics.reasoningTokens ?: 0L,
            cachedDelta = snapshot.metrics.cachedTokens ?: 0L,
            costMicrosDelta = 0L,
            durationDelta = snapshot.durationMs.coerceAtLeast(0L),
            toolCallsDelta = snapshot.metrics.toolCalls.toLong().coerceAtLeast(0L),
            now = snapshot.updatedAt,
        )
        return
    }
    entries.forEachIndexed { idx, model ->
        val cost = io.github.zhh_lgtm.nexo.metrics.AgentTokenCostEstimator.estimate(model.metrics, model.price)
        val currency = cost.currency.orEmpty()
        val costMicros = cost.amount
            ?.multiply(java.math.BigDecimal("1000000"))
            ?.toLong()
            ?.coerceAtLeast(0L) ?: 0L
        upsertDailyRollupRow(
            dao = dao,
            dayEpoch = dayEpoch,
            source = snapshot.source,
            providerId = model.providerId,
            modelId = model.modelId,
            modelName = model.name.ifBlank { model.modelId },
            currency = currency,
            runDelta = if (idx == 0) 1L else 0L,
            succeededDelta = if (idx == 0) succeeded else 0L,
            failedDelta = if (idx == 0) failed else 0L,
            inputDelta = model.metrics.inputTokens ?: 0L,
            outputDelta = model.metrics.outputTokens ?: 0L,
            reasoningDelta = model.metrics.reasoningTokens ?: 0L,
            cachedDelta = model.metrics.cachedTokens ?: 0L,
            costMicrosDelta = costMicros,
            durationDelta = if (idx == 0) snapshot.durationMs.coerceAtLeast(0L) else 0L,
            toolCallsDelta = model.metrics.toolCalls.toLong().coerceAtLeast(0L),
            now = snapshot.updatedAt,
        )
    }
}

private fun upsertDailyRollupRow(
    dao: AgentMetricsDao,
    dayEpoch: Long,
    source: String,
    providerId: String,
    modelId: String,
    modelName: String,
    currency: String,
    runDelta: Long,
    succeededDelta: Long,
    failedDelta: Long,
    inputDelta: Long,
    outputDelta: Long,
    reasoningDelta: Long,
    cachedDelta: Long,
    costMicrosDelta: Long,
    durationDelta: Long,
    toolCallsDelta: Long,
    now: Long,
) {
    val existing = dao.rollup(dayEpoch, source, providerId, modelId, currency)
    val merged = if (existing == null) {
        AgentMetricDailyRollupEntity(
            dayEpoch = dayEpoch,
            source = source,
            providerId = providerId,
            modelId = modelId,
            modelName = modelName,
            currency = currency,
            runCount = runDelta,
            succeededCount = succeededDelta,
            failedCount = failedDelta,
            inputTokens = inputDelta,
            outputTokens = outputDelta,
            reasoningTokens = reasoningDelta,
            cachedTokens = cachedDelta,
            estimatedCostMicros = costMicrosDelta,
            durationMs = durationDelta,
            toolCalls = toolCallsDelta,
            updatedAt = now,
        )
    } else {
        existing.copy(
            modelName = existing.modelName.ifBlank { modelName },
            runCount = existing.runCount + runDelta,
            succeededCount = existing.succeededCount + succeededDelta,
            failedCount = existing.failedCount + failedDelta,
            inputTokens = existing.inputTokens + inputDelta,
            outputTokens = existing.outputTokens + outputDelta,
            reasoningTokens = existing.reasoningTokens + reasoningDelta,
            cachedTokens = existing.cachedTokens + cachedDelta,
            estimatedCostMicros = existing.estimatedCostMicros + costMicrosDelta,
            durationMs = existing.durationMs + durationDelta,
            toolCalls = existing.toolCalls + toolCallsDelta,
            updatedAt = maxOf(existing.updatedAt, now),
        )
    }
    dao.putRollup(merged)
}
