package io.github.zhh_lgtm.nexo.metrics

enum class MetricApprovalPhase { REQUESTED, APPROVED, REJECTED, TIMED_OUT, CANCELLED, FAILED }

sealed interface RunMetricsEvent {
    data class RunStarted(val initialImageBytes: Int) : RunMetricsEvent
    data class RoundStarted(val round: Int) : RunMetricsEvent
    data class RequestStarted(val round: Int) : RunMetricsEvent
    data object RetryScheduled : RunMetricsEvent
    data class CompactionCompleted(val operationId: String) : RunMetricsEvent
    data class ApprovalChanged(val approvalId: String, val phase: MetricApprovalPhase) : RunMetricsEvent
    data class UsageReceived(val round: Int, val usage: AgentRequestUsage) : RunMetricsEvent
    data class ToolStarted(val round: Int, val toolCallId: String, val hosted: Boolean) : RunMetricsEvent
    data class ToolFinished(
        val round: Int,
        val toolCallId: String,
        val hosted: Boolean,
        val success: Boolean?,
    ) : RunMetricsEvent
    data class ToolImagesAttached(val round: Int, val imageBytes: Int) : RunMetricsEvent
}

/** Aggregates model-scoped facts without depending on Runtime event, model, or Android types. */
class RunMetricsAggregator {
    private val rounds = linkedSetOf<Int>()
    private val usage = linkedMapOf<Int, MutableList<AgentRequestUsage?>>()
    private val models = mutableMapOf<Int, Int>()
    private data class Tool(val round: Int, val success: Boolean?)
    private val tools = linkedMapOf<String, Tool>()
    private val imageBytes = mutableMapOf<Int, Long>()
    private val requests = mutableMapOf<Int, Int>()
    private val retries = mutableMapOf<Int, Int>()
    private val compactions = mutableMapOf<Int, MutableSet<String>>()
    private data class Approval(val model: Int, val phase: MetricApprovalPhase)
    private val approvals = linkedMapOf<String, Approval>()
    private val initialImages = mutableMapOf<Int, Long>()
    private var currentModel = 0

    fun modelAttempt(index: Int) {
        currentModel = index
    }

    private fun ensureRound(value: Int) {
        rounds += value
        models.putIfAbsent(value, currentModel)
    }

    private fun tool(round: Int, id: String, hosted: Boolean, outcome: Boolean? = null) {
        ensureRound(round)
        val key = "${if (hosted) "hosted" else "local"}:$round:$id"
        tools[key] = Tool(round, outcome ?: tools[key]?.success)
    }

    fun accept(event: RunMetricsEvent) {
        when (event) {
            is RunMetricsEvent.RunStarted -> initialImages.putIfAbsent(
                currentModel,
                event.initialImageBytes.coerceAtLeast(0).toLong(),
            )
            is RunMetricsEvent.RoundStarted -> ensureRound(event.round)
            is RunMetricsEvent.RequestStarted -> {
                ensureRound(event.round)
                models[event.round] = currentModel
                requests[event.round] = (requests[event.round] ?: 0) + 1
                usage.getOrPut(event.round) { mutableListOf() }.add(null)
            }
            RunMetricsEvent.RetryScheduled -> retries[currentModel] = (retries[currentModel] ?: 0) + 1
            is RunMetricsEvent.CompactionCompleted ->
                compactions.getOrPut(currentModel) { mutableSetOf() } += event.operationId
            is RunMetricsEvent.ApprovalChanged -> {
                val existing = approvals[event.approvalId]
                if (existing == null || existing.phase == MetricApprovalPhase.REQUESTED) {
                    approvals[event.approvalId] = Approval(existing?.model ?: currentModel, event.phase)
                }
            }
            is RunMetricsEvent.UsageReceived -> {
                ensureRound(event.round)
                val attempts = usage.getOrPut(event.round) { mutableListOf() }
                if (attempts.isEmpty()) attempts.add(event.usage) else attempts[attempts.lastIndex] = event.usage
            }
            is RunMetricsEvent.ToolStarted -> tool(event.round, event.toolCallId, event.hosted)
            is RunMetricsEvent.ToolFinished -> tool(event.round, event.toolCallId, event.hosted, event.success)
            is RunMetricsEvent.ToolImagesAttached -> {
                ensureRound(event.round)
                imageBytes[event.round] = (imageBytes[event.round] ?: 0L) + event.imageBytes.coerceAtLeast(0)
            }
        }
    }

    fun snapshot(modelIndex: Int? = null): AgentRunMetrics {
        val selectedRounds = rounds.filter { modelIndex == null || models[it] == modelIndex }
        val selectedAttempts = selectedRounds.map { usage[it].orEmpty() }
        val selectedUsage = selectedAttempts.flatten().filterNotNull()
        fun sum(field: (AgentRequestUsage) -> Long?): Long? = selectedUsage.mapNotNull(field)
            .takeIf { it.isNotEmpty() }?.sum()
        val outcomes = tools.values.filter { it.round in selectedRounds }.map { it.success }
        val approvalPhases = approvals.values
            .filter { modelIndex == null || it.model == modelIndex }
            .map { it.phase }
        val billingComplete = selectedAttempts.count { attempts ->
            attempts.isNotEmpty() && attempts.all { requestUsage ->
                requestUsage != null && listOf(
                    requestUsage.uncachedInputTokens,
                    requestUsage.cacheReadTokens,
                    requestUsage.cacheWriteTokens,
                    requestUsage.billableOutputTokens,
                ).all { it != null }
            }
        }
        return AgentRunMetrics(
            rounds = selectedRounds.size,
            toolCalls = outcomes.size,
            succeededTools = outcomes.count { it == true },
            failedTools = outcomes.count { it == false },
            unresolvedTools = outcomes.count { it == null },
            inputTokens = sum { it.inputTokens },
            outputTokens = sum { it.outputTokens },
            reasoningTokens = sum { it.reasoningTokens },
            cachedTokens = sum { it.cachedTokens },
            contextTokens = selectedUsage.lastOrNull { it.contextTokens != null }?.contextTokens,
            inputReportedRounds = selectedAttempts.count { it.isNotEmpty() && it.all { attempt -> attempt?.inputTokens != null } },
            outputReportedRounds = selectedAttempts.count { it.isNotEmpty() && it.all { attempt -> attempt?.outputTokens != null } },
            imageBytes = selectedRounds.sumOf { imageBytes[it] ?: 0L } +
                initialImages.filterKeys { modelIndex == null || it == modelIndex }.values.sum(),
            requestAttempts = selectedRounds.sumOf { requests[it] ?: 0 },
            retries = retries.filterKeys { modelIndex == null || it == modelIndex }.values.sum(),
            completedCompactions = compactions.filterKeys { modelIndex == null || it == modelIndex }
                .values.sumOf { it.size },
            approvalRequests = approvalPhases.size,
            approvalsApproved = approvalPhases.count { it == MetricApprovalPhase.APPROVED },
            approvalsRejected = approvalPhases.count { it == MetricApprovalPhase.REJECTED },
            approvalsTimedOut = approvalPhases.count { it == MetricApprovalPhase.TIMED_OUT },
            approvalsCancelled = approvalPhases.count { it == MetricApprovalPhase.CANCELLED },
            approvalsFailed = approvalPhases.count { it == MetricApprovalPhase.FAILED },
            uncachedInputTokens = sum { it.uncachedInputTokens },
            cacheReadTokens = sum { it.cacheReadTokens },
            cacheWriteTokens = sum { it.cacheWriteTokens },
            billableOutputTokens = sum { it.billableOutputTokens },
            billingReportedRounds = billingComplete,
        )
    }
}
