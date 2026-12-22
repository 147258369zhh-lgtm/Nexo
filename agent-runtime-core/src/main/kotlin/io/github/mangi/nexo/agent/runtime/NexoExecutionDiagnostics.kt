package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.data.repository.ExecutionLedger
import io.github.zhh_lgtm.nexo.application.api.ExecutionRunSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.ExecutionItem
import io.github.zhh_lgtm.nexo.kernel.api.ItemKind
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import io.github.zhh_lgtm.nexo.metrics.AgentMetricStatus
import io.github.zhh_lgtm.nexo.metrics.MetricRun
import org.json.JSONArray
import org.json.JSONObject

/** Single-truth read-only inspection directly over `nexo_run.db` (`ExecutionLedger` / `RunJournal`). */
object NexoExecutionDiagnostics {
    const val RECOVERY_AUTHORITY = "nexo_run.db"

    fun report(store: ExecutionLedger, metrics: List<MetricRun>, limit: Int = 20): JSONObject {
        val requiredRuns = minOf(limit.coerceIn(1, 200), 20)
        val byRun = metrics.filter { it.recordId == it.runId }.associateBy { LegacyRunIds.runId(it.runId) }
        val rows = store.recent(limit).map { run -> inspect(store, run, byRun[run.request.runId]) }
        return JSONObject()
            .put("sampledRuns", rows.size)
            .put("ledgerStorage", JSONObject(store.storageUsage()))
            .put("matchingMetricsRuns", rows.count { it.optString("metricsComparison") == "match" })
            .put("verifiedCheckpoints", rows.count { it.optString("checkpointVerification") == "valid" })
            .put("matchedUiProjections", rows.count { it.optJSONObject("uiProjection")?.optString("status") == "match" })
            .put("requiredRuns", requiredRuns)
            .put("runs", JSONArray(rows))
            .put("recoveryAuthority", RECOVERY_AUTHORITY)
            .put("recoveryEnabled", true)
            .put("fullComparisonComplete", rows.size >= requiredRuns && rows.all { it.optBoolean("complete") })
            .put(
                "uiProjectionComparison",
                if (rows.isNotEmpty() && rows.all { it.optJSONObject("uiProjection")?.optString("status") == "match" }) {
                    "complete"
                } else {
                    "pending"
                },
            )
    }

    fun inspect(
        store: ExecutionLedger,
        run: ExecutionRunSnapshot,
        metrics: MetricRun?,
    ): JSONObject {
        var after = -1L
        val tools = linkedSetOf<String>()
        val settled = linkedSetOf<String>()
        val workflowStarts = linkedSetOf<String>()
        val workflowSettled = linkedSetOf<String>()
        var workflowRevisions = 0
        var requests = 0
        var last = -1L
        var gap = false
        while (true) {
            val page = store.timeline(run.request.runId, after, 200)
            if (page.isEmpty()) break
            page.forEach { commit ->
                if (commit.event.sequence != last + 1) gap = true
                last = commit.event.sequence
                when (commit.event.type) {
                    RunEventType.TOOL_ITEM_STARTED -> commit.event.itemId?.value?.let(tools::add)
                    RunEventType.TOOL_ITEM_COMPLETED -> if (commit.fact.success != null) commit.event.itemId?.value?.let(settled::add)
                    RunEventType.MODEL_REQUEST_STARTED -> requests++
                    RunEventType.WORKFLOW_UPDATE_STARTED -> commit.event.itemId?.value?.let(workflowStarts::add)
                    RunEventType.WORKFLOW_UPDATE_FAILED,
                    RunEventType.GOAL_UPDATED,
                    RunEventType.PLAN_UPDATED,
                    RunEventType.NOTEPAD_UPDATED,
                    -> {
                        commit.event.itemId?.value?.let(workflowSettled::add)
                        if (commit.fact.success == true && commit.fact.payloadRef != null) workflowRevisions++
                    }
                    else -> Unit
                }
            }
            after = page.last().event.sequence
        }

        val checkpointReport = inspectCheckpoint(store, run)
        val checkpointStatus = checkpointReport.optString("status", "missing")
        val omittedImages = checkpointReport.optInt("omittedInputImages", 0)
        val uiProjectionReport = inspectUiProjection(store, run)
        val uiStatus = uiProjectionReport.optString("status", "missing")

        val issues = mutableListOf<String>()
        val changed = store.find(run.request.runId)?.lastSequence != run.lastSequence
        if (changed) issues += "RUN_CHANGED_DURING_INSPECTION"
        else if (gap || last != run.lastSequence) issues += "EVENT_SEQUENCE_MISMATCH"
        if (checkpointStatus !in setOf("valid", "missing", "archived")) issues += "CHECKPOINT_INVALID"
        when (uiStatus) {
            "mismatch" -> issues += "UI_PROJECTION_MISMATCH"
            "missing" -> issues += "UI_PROJECTION_MISSING"
            "unreadable" -> issues += "UI_PROJECTION_UNREADABLE"
        }
        val unresolvedWorkflow = workflowStarts.count { it !in workflowSettled }
        if (unresolvedWorkflow > 0) issues += "UNRESOLVED_WORKFLOW_EFFECT"
        val expectedStatus = if (run.state in ExecutionLedger.terminalStates) {
            run.state.name.lowercase()
        } else {
            AgentMetricStatus.RUNNING
        }
        val metricsStatus = when {
            changed -> "pending"
            metrics == null -> "missing"
            metrics.metrics.toolCalls != tools.size ||
                metrics.metrics.requestAttempts != requests ||
                metrics.status != expectedStatus -> {
                issues += "METRICS_MISMATCH"
                "mismatch"
            }
            else -> "match"
        }
        val modelBudget = runCatching { store.modelBudgetTotals(run.request.runId) }
        val modelBudgetJson = modelBudget.getOrNull()?.let { totals ->
            JSONObject()
                .put("familyRunId", totals.familyRunId.value)
                .put("requests", totals.requests)
                .put("openRequests", totals.openRequests)
                .put("unknownCharges", totals.unknownCharges)
                .put("knownCostMicros", totals.knownCostMicros)
                .put("currency", totals.currency)
                .put("costLimitMicros", totals.costLimitMicros ?: JSONObject.NULL)
                .put("reservedCostMicros", totals.reservedCostMicros)
        }
        if (modelBudget.isFailure) issues += "MODEL_BUDGET_UNAVAILABLE"
        val pendingEffectReviews = store.pendingEffectReviewCount(run.request.runId)
        if (pendingEffectReviews > 0) issues += "EFFECT_REVIEW_REQUIRED"
        val complete = !changed && !gap && metricsStatus == "match" && checkpointStatus == "valid" &&
            uiStatus == "match" && issues.isEmpty()

        return JSONObject()
            .put("runId", run.request.runId.value)
            .put("source", run.request.source.name)
            .put("state", run.state.name)
            .put("parentRunId", run.request.parentRunId?.value ?: JSONObject.NULL)
            .put("lastSequence", run.lastSequence)
            .put("checkpointSequence", run.checkpointSequence ?: JSONObject.NULL)
            .put("checkpointVerification", checkpointStatus)
            .put("unresolvedToolEffects", tools.count { it !in settled })
            .put("pendingEffectReviews", pendingEffectReviews)
            .put("unresolvedWorkflowEffects", unresolvedWorkflow)
            .put("workflowRevisions", workflowRevisions)
            .put("inputImagesRequireReattach", omittedImages > 0)
            .put("toolCalls", tools.size)
            .put("modelRequests", requests)
            .put("metricsComparison", metricsStatus)
            .put("issues", JSONArray(issues))
            .put("recoveryAuthority", RECOVERY_AUTHORITY)
            .put("checkpoint", checkpointReport)
            .put("uiProjection", uiProjectionReport)
            .put("complete", complete)
            .put("modelBudget", modelBudgetJson ?: JSONObject.NULL)
    }

    private fun validArchive(summary: String, run: ExecutionRunSnapshot): Boolean {
        if (run.state !in setOf(RunState.SUCCEEDED, RunState.FAILED, RunState.CANCELLED)) return false
        val value = try {
            JSONObject(summary)
        } catch (_: org.json.JSONException) {
            return false
        }
        return value.optString("format") == "nexo-checkpoint-summary" &&
            value.optInt("schema_version") == 1 && value.optString("run_id") == run.request.runId.value &&
            value.optJSONArray("references") != null && value.optJSONObject("retained_fields") != null &&
            value.optJSONArray("ledger_payload_refs") != null
    }

    private fun inspectCheckpoint(store: ExecutionLedger, run: ExecutionRunSnapshot): JSONObject {
        val loaded = runCatching { store.checkpoint(run.request.runId) }
        if (loaded.isFailure) {
            return JSONObject()
                .put("status", "corrupt")
                .put("digestVerified", false)
                .put("omittedInputImages", 0)
                .put("issues", JSONArray(listOf("CHECKPOINT_UNREADABLE")))
        }
        val checkpoint = loaded.getOrNull() ?: run {
            val summary = store.checkpointSummary(run.request.runId)
            val status = when {
                summary == null -> "missing"
                validArchive(summary, run) -> "archived"
                else -> "invalid_content"
            }
            val issues = when (status) {
                "archived" -> emptyList()
                "missing" -> listOf("CHECKPOINT_MISSING")
                else -> listOf("CHECKPOINT_ARCHIVE_INVALID")
            }
            return JSONObject()
                .put("status", status)
                .put("digestVerified", false)
                .put("omittedInputImages", 0)
                .put("issues", JSONArray(issues))
        }

        val parsed = runCatching { JSONObject(checkpoint.payload) }.getOrNull()
        if (parsed == null) {
            return JSONObject()
                .put("status", "invalid_content")
                .put("digestVerified", checkpoint.sha256.isNotBlank())
                .put("digest", checkpoint.sha256)
                .put("throughSequence", checkpoint.throughSequence)
                .put("omittedInputImages", 0)
                .put("issues", JSONArray(listOf("CHECKPOINT_CONTENT_UNREADABLE")))
        }

        val issues = linkedSetOf<String>()
        if (checkpoint.sha256.isBlank()) issues += "CHECKPOINT_DIGEST_MISSING"
        if (checkpoint.throughSequence > run.lastSequence) issues += "CHECKPOINT_AHEAD_OF_EVENTS"
        val omittedImages = parsed.optInt("omitted_input_images", 0).coerceAtLeast(0)
        val status = if (issues.isEmpty()) "valid" else "invalid"
        return JSONObject()
            .put("status", status)
            .put("digestVerified", checkpoint.sha256.isNotBlank())
            .put("digest", checkpoint.sha256)
            .put("throughSequence", checkpoint.throughSequence)
            .put("omittedInputImages", omittedImages)
            .put("inputImagesRequireReattach", omittedImages > 0)
            .put("issues", JSONArray(issues.sorted()))
    }

    private fun inspectUiProjection(store: ExecutionLedger, run: ExecutionRunSnapshot): JSONObject {
        val loaded = runCatching { store.items(run.request.runId) }
        if (loaded.isFailure) {
            return JSONObject()
                .put("status", "unreadable")
                .put("items", 0)
                .put("toolItems", 0)
                .put("openItems", 0)
                .put("issues", JSONArray(listOf("UI_PROJECTION_UNREADABLE")))
        }
        val items: List<ExecutionItem> = loaded.getOrThrow()
        val issues = linkedSetOf<String>()
        if (run.state in ExecutionLedger.terminalStates) {
            val openActive = items.count { item ->
                item.completedAt == null && item.state in setOf(
                    RunState.RUNNING,
                    RunState.WAITING_USER,
                    RunState.WAITING_AUTH,
                    RunState.WAITING_FOR_APPROVAL,
                    RunState.WAITING_EVENT,
                    RunState.PAUSED,
                    RunState.VERIFYING,
                )
            }
            if (openActive > 0) issues += "UI_ITEM_LEFT_OPEN"
        }
        val kinds = items.groupingBy { it.kind.name }.eachCount()
        val status = if (issues.isEmpty()) "match" else "mismatch"
        return JSONObject()
            .put("status", status)
            .put("items", items.size)
            .put("toolItems", kinds[ItemKind.TOOL_CALL.name] ?: 0)
            .put("openItems", items.count { it.completedAt == null })
            .put("kinds", JSONObject().also { obj -> kinds.toSortedMap().forEach { (k, v) -> obj.put(k, v) } })
            .put("issues", JSONArray(issues.sorted()))
    }
}
