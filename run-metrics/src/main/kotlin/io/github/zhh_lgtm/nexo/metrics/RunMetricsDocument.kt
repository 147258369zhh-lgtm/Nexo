package io.github.zhh_lgtm.nexo.metrics

import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

data class AgentMetricsExportResult(val exportedRuns: Int, val missingRuns: Int)

/** Bounded diagnostic format. No prompts, tool arguments or credentials are serialized. */
object RunMetricsDocument {
    const val MAX_RUNS = 256
    const val MAX_BYTES = 16L * 1024 * 1024

    suspend fun writeDocument(output: OutputStream, details: List<MetricDetail>, missingRuns: Int = 0) {
        require(details.size <= MAX_RUNS)
        val header = JSONObject().put("type", "nexo_run_diagnostics").put("version", 3)
            .put("exported_at", System.currentTimeMillis()).put("run_count", details.size).put("missing_runs", missingRuns)
            .put("usage_policy", "reported_values_only_null_is_unknown")
            .put("privacy", "structured_metadata_only_no_conversation_credentials_arguments_or_results")
            .put("cost_policy", "manual_rates_frozen_at_model_attempt_root_and_registered_children_separate_currencies_token_estimates_only")
            .put("request_policy", "one_row_per_actual_provider_http_attempt_null_usage_is_unknown")
        // One run at a time bounds the JSON allocation. The caller owns and closes its output.
        val writer = output.writer(Charsets.UTF_8)
        var writtenBytes = 0L
        fun write(value: String) {
            writtenBytes += value.toByteArray(Charsets.UTF_8).size
            if (writtenBytes > MAX_BYTES) throw IOException("METRICS_EXPORT_TOO_LARGE")
            writer.write(value)
        }
        write(header.toString().dropLast(1) + ",\"runs\":[")
        details.forEachIndexed { index, detail ->
            currentCoroutineContext().ensureActive()
            if (index > 0) write(",")
            write(runJson(detail).toString())
        }
        write("]}")
        writer.flush()
    }

    private fun runJson(detail: MetricDetail): JSONObject {
        val run = detail.run
        val billable = detail.models + detail.children.map { it.asModel() }
        val costs = AgentTokenCostEstimator.summarize(billable, maxOf(1, billable.size))
        // Root request start offsets use the run's monotonic clock, including waits between attempts.
        val firstRootText = detail.requests.asSequence().filter { it.scopeId.isEmpty() }.mapNotNull { request ->
            val text = request.firstTextMs ?: return@mapNotNull null
            val start = request.startedElapsedMs
            if (text < 0 || start < 0 || start > Long.MAX_VALUE - text ||
                (request.totalMs != null && text > request.totalMs)) null else start + text
        }.minOrNull()
        return JSONObject().put("record_id", run.recordId).put("run_id", run.runId)
            .put("source", run.source).put("operation", run.operation).put("conversation_id", run.conversationId)
            .put("room_id", run.roomId).put("task_id", run.taskId).put("project_id", run.projectId)
            .put("started_at", run.startedAt).put("updated_at", run.updatedAt)
            .put("completed_at", run.completedAt ?: JSONObject.NULL).put("duration_ms", run.durationMs)
            .put("root_first_observed_text_elapsed_ms", firstRootText ?: JSONObject.NULL)
            .put("status", run.status).put("revision", run.revision).put("usage", usageJson(run.metrics))
            .put("omitted_trace_steps", run.omittedTraceSteps)
            .put("token_cost", JSONObject().put("complete_model_attempts", costs.completeModels).put("model_attempts", costs.totalModels)
                .put("currencies", JSONArray(costs.currencies.map { JSONObject().put("currency", it.currency)
                    .put("known_amount", it.amount.stripTrailingZeros().toPlainString()) })))
            .put("models", JSONArray(detail.models.sortedBy { it.index }.map { model ->
                JSONObject().put("attempt", model.index).put("provider_id", model.providerId)
                    .put("model_id", model.modelId).put("name", model.name).put("usage", usageJson(model.metrics))
                    .put("price_captured", model.priceCaptured).put("price", model.price?.let(::priceJson) ?: JSONObject.NULL)
                    .put("token_cost", costJson(AgentTokenCostEstimator.estimate(model.metrics, model.price)))
            }))
            .put("children", JSONArray(detail.children.sortedBy { it.index }.map { child ->
                JSONObject().put("scope_id", child.scopeId).put("parent_scope_id", child.parentScopeId)
                    .put("kind", child.kind).put("index", child.index).put("parent_round", child.parentRound ?: JSONObject.NULL)
                    .put("tool_call_id", child.toolCallId).put("started_at", child.startedAt)
                    .put("completed_at", child.completedAt ?: JSONObject.NULL).put("duration_ms", child.durationMs)
                    .put("status", child.status).put("revision", child.revision).put("provider_id", child.providerId)
                    .put("model_id", child.modelId).put("name", child.name).put("usage", usageJson(child.metrics))
                    .put("price_captured", child.priceCaptured).put("price", child.price?.let(::priceJson) ?: JSONObject.NULL)
                    .put("token_cost", costJson(AgentTokenCostEstimator.estimate(child.metrics, child.price)))
            }))
            .put("phases", JSONArray(detail.phases.map { sample ->
                JSONObject().put("phase", sample.phase).put("completed_at", sample.completedAt)
                    .put("elapsed_ms", sample.elapsedMs).put("outcome", sample.outcome)
            }))
            .put("requests", JSONArray(detail.requests.sortedBy { it.startedElapsedMs }.map { request ->
                JSONObject().put("request_id", request.requestId).put("scope_id", request.scopeId)
                    .put("provider_id", request.providerId).put("model_id", request.modelId).put("name", request.name)
                    .put("round", request.round ?: JSONObject.NULL).put("attempt", request.attempt)
                    .put("started_at", request.startedAt).put("started_elapsed_ms", request.startedElapsedMs)
                    .put("completed_at", request.completedAt ?: JSONObject.NULL)
                    .put("completed_elapsed_ms", request.completedElapsedMs ?: JSONObject.NULL)
                    .put("status", request.status).put("http_code", request.httpCode ?: JSONObject.NULL)
                    .put("failure_code", request.failureCode).put("response_ms", request.responseMs ?: JSONObject.NULL)
                    .put("first_text_ms", request.firstTextMs ?: JSONObject.NULL).put("total_ms", request.totalMs ?: JSONObject.NULL)
                    .put("local_runtime", request.localRuntime?.let(::localRuntimeJson) ?: JSONObject.NULL)
                    .put("usage", requestUsageJson(request.usage)).put("price_captured", request.priceCaptured)
                    .put("price", request.price?.let(::priceJson) ?: JSONObject.NULL)
                    .put("token_cost", costJson(AgentTokenCostEstimator.estimateRequest(request.usage, request.price)))
            }))
            .put("trace", JSONArray(detail.trace.sortedBy { it.sequence }.takeLast(MAX_RUN_TRACE_STEPS).map { step ->
                JSONObject().put("sequence", step.sequence).put("elapsed_ms", step.elapsedMs).put("kind", step.kind)
                    .put("round", step.round ?: JSONObject.NULL).put("label", step.label)
                    .put("success", step.success ?: JSONObject.NULL)
            }))
    }

    private fun localRuntimeJson(metrics: LocalRuntimeMetrics) = JSONObject()
        .put("backend", metrics.backend.name)
        .put("load_ms", metrics.loadMs ?: JSONObject.NULL)
        .put("first_token_ms", metrics.firstTokenMs ?: JSONObject.NULL)
        .put("observed_first_token_ms", metrics.observedFirstTokenMs ?: JSONObject.NULL)
        .put("engine_first_token_ms", metrics.engineFirstTokenMs ?: JSONObject.NULL)
        .put("prefill_ms", metrics.prefillMs ?: JSONObject.NULL)
        .put("decode_ms", metrics.decodeMs ?: JSONObject.NULL)
        .put("generated_tokens", metrics.generatedTokens ?: JSONObject.NULL)
        .put("tokens_per_second", metrics.tokensPerSecond?.takeIf { it.isFinite() && it >= 0 } ?: JSONObject.NULL)
        .put("decode_rate_source", metrics.decodeRateSource?.takeIf { it == "engine" || it == "estimated" } ?: JSONObject.NULL)

    private fun requestUsageJson(usage: AgentRequestUsage) = JSONObject()
        .put("input_tokens", usage.inputTokens ?: JSONObject.NULL)
        .put("output_tokens", usage.outputTokens ?: JSONObject.NULL)
        .put("reasoning_tokens", usage.reasoningTokens ?: JSONObject.NULL)
        .put("cached_tokens", usage.cachedTokens ?: JSONObject.NULL)
        .put("context_tokens", usage.contextTokens ?: JSONObject.NULL)
        .put("uncached_input_tokens", usage.uncachedInputTokens ?: JSONObject.NULL)
        .put("cache_read_tokens", usage.cacheReadTokens ?: JSONObject.NULL)
        .put("cache_write_tokens", usage.cacheWriteTokens ?: JSONObject.NULL)
        .put("billable_output_tokens", usage.billableOutputTokens ?: JSONObject.NULL)

    private fun usageJson(usage: AgentRunMetrics) = JSONObject().put("rounds", usage.rounds)
        .put("tool_calls", usage.toolCalls).put("succeeded_tools", usage.succeededTools)
        .put("failed_tools", usage.failedTools).put("unresolved_tools", usage.unresolvedTools)
        .put("input_tokens", usage.inputTokens ?: JSONObject.NULL).put("output_tokens", usage.outputTokens ?: JSONObject.NULL)
        .put("reasoning_tokens", usage.reasoningTokens ?: JSONObject.NULL).put("cached_tokens", usage.cachedTokens ?: JSONObject.NULL)
        .put("context_tokens", usage.contextTokens ?: JSONObject.NULL).put("input_reported_rounds", usage.inputReportedRounds)
        .put("output_reported_rounds", usage.outputReportedRounds).put("usage_complete", usage.usageComplete)
        .put("image_bytes", usage.imageBytes).put("requests", usage.requestAttempts)
        .put("retries", usage.retries).put("completed_compactions", usage.completedCompactions)
        .put("uncached_input_tokens", usage.uncachedInputTokens ?: JSONObject.NULL)
        .put("cache_read_tokens", usage.cacheReadTokens ?: JSONObject.NULL)
        .put("cache_write_tokens", usage.cacheWriteTokens ?: JSONObject.NULL)
        .put("billable_output_tokens", usage.billableOutputTokens ?: JSONObject.NULL)
        .put("billing_reported_rounds", usage.billingReportedRounds)

    private fun priceJson(price: AgentTokenPrice): JSONObject = JSONObject().put("revision", price.revision)
        .put("currency", price.currency).put("rate_unit", "per_million_tokens")
        .put("input", price.input).put("output", price.output)
        .put("cache_read", price.cacheRead ?: JSONObject.NULL).put("cache_write", price.cacheWrite ?: JSONObject.NULL)
        .put("captured_at", price.capturedAt)

    private fun costJson(cost: AgentTokenCost) = JSONObject().put("currency", cost.currency ?: JSONObject.NULL)
        .put("known_amount", cost.amount?.stripTrailingZeros()?.toPlainString() ?: JSONObject.NULL).put("complete", cost.complete)
}
