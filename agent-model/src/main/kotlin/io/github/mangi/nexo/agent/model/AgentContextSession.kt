package io.github.mangi.nexo.agent.model

import io.github.zhh_lgtm.nexo.run.RunStopSignal
import io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER
import io.github.mangi.nexo.agent.prompt.PromptModel
import org.json.JSONArray

/** 管理可替换的模型上下文；持久快照先提交，运行 transcript 始终追加。 */
class AgentContextSession(
    private val config: PromptModel,
    private val messages: JSONArray,
    systemCount: Int,
    private val host: Host,
) {
    interface Host : AgentContextCompactor.Runtime {
        val budget: AgentModelContextBudget
        val operationId: String
        val embeddedProvider: Boolean
        fun emit(update: ContextCompactionUpdate)
        fun sensitiveToolCallIds(): Set<String>
        fun currentSystemCount(): Int
        fun transcriptSize(): Int
        fun publishSnapshot(snapshot: AgentContextSnapshot)
        fun estimateProviderInputTokens(messages: JSONArray, tools: JSONArray): Int?
        fun createCompactor(): AgentContextCompactor
    }

    private val budget = host.budget
    private var inputTokens: Int? = null
    private var compacted = false
    private var lastDemotedToolResults = 0
    private var consumedSupplementCount = 0
    private var consumedUserTurns = (systemCount until messages.length()).sumOf {
        val message = messages.getJSONObject(it)
        message.optInt("_nexo_compacted_users") +
            if (AgentConversationCodec.isActualUserInput(message)) 1 else 0
    }
    private var committedSnapshot: AgentContextSnapshot? = null

    fun snapshot(): AgentContextSnapshot? = committedSnapshot

    fun observeInputTokens(tokens: Int?) {
        inputTokens = tokens?.takeIf { it >= 0 }
    }

    fun userAppended() {
        consumedUserTurns++
        consumedSupplementCount++
    }

    private fun publishSnapshot(candidate: JSONArray = messages) {
        if (!compacted) return
        val snapshot = createSnapshot(candidate)
        snapshot.encode()
        host.publishSnapshot(snapshot)
        committedSnapshot = snapshot
    }

    private fun createSnapshot(candidate: JSONArray): AgentContextSnapshot {
        val history = durableHistory(candidate)
        return AgentContextSnapshot(
            operationId = host.operationId,
            messages = history,
            coveredUserTurns = history.sumOf { it.compactedUserTurns },
            consumedUserTurns = consumedUserTurns,
            consumedSupplementCount = consumedSupplementCount,
            consumedTranscriptMessages = host.transcriptSize(),
            estimatedInputTokens = AgentModelContextBudgetPolicy.estimateMessages(AssistantScreenContextProjection.project(candidate)),
            usableInputBudgetTokens = budget.usableInputTokens,
            outputReserveTokens = budget.outputReserveTokens,
            demotedToolResults = lastDemotedToolResults,
        )
    }

    /** Called only after the whole batch is journaled. Never force a summary or drop turns here. */
    fun compactCompletedTask() {
        val micro = AgentContextMicroCompactor.microCompact(messages, host.currentSystemCount(), keepRecentToolRounds = 1)
        if (!micro.reduced) return
        val operation = java.util.UUID.randomUUID().toString()
        host.emit(ContextCompactionUpdate(operation, ContextCompactionUpdate.PHASE_STARTED, micro.tokensBefore))
        try {
            commitCompactedCandidate(micro.messages, micro.foldedToolResults, operation, micro.tokensBefore, "MICRO_COMPACTED")
        } catch (failure: Exception) {
            if (failure is RunStopSignal || failure is kotlinx.coroutines.CancellationException || failure is InterruptedException) throw failure
            host.checkActive()
            host.emit(ContextCompactionUpdate(operation, "failed", micro.tokensBefore, reasonCode = "CONTEXT_CHECKPOINT_FAILED"))
            throw failure
        }
    }

    suspend fun compact(
        force: Boolean = false,
        final: Boolean = false,
        selection: IntRange? = null,
        tools: JSONArray = JSONArray(),
        selections: List<IntRange> = emptyList(),
    ) {
        val before = inputTokens
        if (SignedToolContext.hasPendingResponse(messages)) {
            if (force) {
                throw SignedToolContext.compactionFailure(messages)
            }
            return
        }
        val toolTokens = AgentModelContextBudgetPolicy.estimateTextTokens(tools.toString())
        val localEstimate = AgentModelContextBudgetPolicy.estimateMessages(AssistantScreenContextProjection.project(messages)) + toolTokens
        val providerEstimate = if (before == null && !force && config.autoCompactionEnabled && config.knownContextWindow != null) {
            try {
                host.estimateProviderInputTokens(messages, tools)
            } catch (failure: Exception) {
                if (failure is RunStopSignal || failure is kotlinx.coroutines.CancellationException || failure is InterruptedException) throw failure
                host.checkActive()
                null
            }
        } else null
        // A third-party tokenizer estimate cannot weaken the existing conservative window check.
        val estimatedBefore = maxOf(localEstimate, providerEstimate ?: 0)
        val shouldCompact = force || (
            config.autoCompactionEnabled &&
                AgentModelContextBudgetPolicy.shouldCompact(budget, before, estimatedBefore)
            )
        // Embedded runtimes enforce a deterministic suffix fit on every request. Re-running the
        // same small model to summarize its window adds a slow prefill + generation round and can
        // itself overflow on 4K devices. For manual compaction, run zero-cost L1 micro-compaction
        // instead of silently returning with no user feedback.
        if (shouldCompact && host.embeddedProvider) {
            if (!force) return
            val operation = java.util.UUID.randomUUID().toString()
            val reportedBefore = before ?: estimatedBefore
            val micro = AgentContextMicroCompactor.microCompact(messages, host.currentSystemCount(), keepRecentToolRounds = 1)
            if (micro.reduced) {
                host.emit(ContextCompactionUpdate(operation, ContextCompactionUpdate.PHASE_STARTED, reportedBefore))
                commitCompactedCandidate(micro.messages, micro.foldedToolResults, operation, reportedBefore, "MICRO_COMPACTED")
                return
            }
            val failure = AgentModelFailure(
                "CONTEXT_NOT_COMPACTABLE",
                false,
                "端侧内置模型当前没有可折叠的超长旧工具输出，发送时会自动按本地窗口裁剪。",
            )
            host.emit(ContextCompactionUpdate(operation, "failed", reportedBefore, reasonCode = failure.code))
            if (!final) throw failure
            committedSnapshot = createSnapshot(messages)
            return
        }
        // A first prompt (including automatic screen observations) has no completed
        // history to summarize. Let the provider validate that request rather than
        // reporting a failed compression operation that could never reduce it.
        if (shouldCompact && !force && !hasCompactableHistory()) {
            val micro = AgentContextMicroCompactor.microCompact(messages, host.currentSystemCount())
            if (micro.reduced) {
                val operation = java.util.UUID.randomUUID().toString()
                val reportedBefore = before ?: estimatedBefore
                host.emit(ContextCompactionUpdate(operation, ContextCompactionUpdate.PHASE_STARTED, reportedBefore))
                commitCompactedCandidate(micro.messages, micro.foldedToolResults, operation, reportedBefore, "MICRO_COMPACTED")
            }
            return
        }
        if (!shouldCompact) {
            try {
                publishSnapshot()
            } catch (failure: Exception) {
                if (failure is RunStopSignal || failure is kotlinx.coroutines.CancellationException || failure is InterruptedException) throw failure
                host.checkActive()
                if (!final) throw failure
                committedSnapshot = createSnapshot(messages)
                host.emit(ContextCompactionUpdate(host.operationId, "failed", before, reasonCode = "CONTEXT_CHECKPOINT_FAILED"))
            }
            return
        }
        val operation = java.util.UUID.randomUUID().toString()
        val reportedBefore = before ?: estimatedBefore
        host.emit(ContextCompactionUpdate(operation, ContextCompactionUpdate.PHASE_STARTED, reportedBefore))
        val systemCount = host.currentSystemCount()
        try {
            // L1 零成本微压缩：自动压缩时先折叠旧工具超长输出，已回到安全阈值以下则免调摘要模型。
            if (!force && selection == null && selections.isEmpty()) {
                val micro = AgentContextMicroCompactor.microCompact(messages, systemCount)
                if (micro.reduced && micro.tokensAfter + toolTokens < budget.triggerInputTokens) {
                    commitCompactedCandidate(micro.messages, micro.foldedToolResults, operation, reportedBefore, "MICRO_COMPACTED")
                    return
                }
            }
            val compactor = host.createCompactor()
            // UI selections are relative to persisted conversation history; provider system
            // messages are prepended here and must never be user-selectable.
            var candidate = if (selections.isNotEmpty()) {
                val absoluteRanges = selections.map { (it.first + systemCount)..(it.last + systemCount) }
                compactor.compactMultiple(messages, systemCount, host.sensitiveToolCallIds(), absoluteRanges)
            } else {
                val absoluteSelection = selection?.let { (it.first + systemCount)..(it.last + systemCount) }
                compactor.compact(
                    messages, systemCount, host.sensitiveToolCallIds(), absoluteSelection,
                    preserveFinalAnswerOnFallback = final && absoluteSelection == null,
                )
            }
            var demotedCount = compactor.lastDemotedToolResults
            var reasonCode = if (compactor.lastUsedDeterministicFallback) "DETERMINISTIC_FALLBACK" else ""
            var candidateTokens = AgentModelContextBudgetPolicy.estimateMessages(AssistantScreenContextProjection.project(candidate))
            if (candidateTokens + toolTokens > budget.usableInputTokens) {
                // 二次抢救：对摘要后残余的旧工具结果再做一次 L1 微压缩，避免因工具目录占比大白白丢弃有效摘要。
                val pruned = AgentContextMicroCompactor.microCompact(candidate, systemCount, keepRecentToolRounds = 1)
                if (pruned.reduced) {
                    candidate = pruned.messages
                    demotedCount += pruned.foldedToolResults
                    candidateTokens = pruned.tokensAfter
                }
            }
            if (candidateTokens + toolTokens > budget.usableInputTokens) {
                if (!final && selection == null && selections.isEmpty()) {
                    val targetTokens = (budget.usableInputTokens - toolTokens).coerceAtLeast(1_024)
                    val trimmed = AgentContextMicroCompactor.emergencyFallback(
                        messages = candidate,
                        systemCount = systemCount,
                        sensitiveIds = host.sensitiveToolCallIds(),
                        targetInputTokens = targetTokens,
                        runtime = host,
                        operationId = host.operationId,
                    )
                    if (trimmed.reduced) {
                        candidate = trimmed.messages
                        demotedCount += trimmed.foldedToolResults
                        candidateTokens = trimmed.tokensAfter
                        if (reasonCode.isBlank()) reasonCode = "DETERMINISTIC_FALLBACK"
                    }
                }
                val stillOverBudget = candidateTokens + toolTokens > budget.usableInputTokens
                val meaningfullyReduced = candidateTokens + toolTokens < localEstimate
                if (stillOverBudget && !(force && meaningfullyReduced)) {
                    throw AgentModelFailure("CONTEXT_COMPACTION_INSUFFICIENT", false,
                        "系统提示、工具目录和保留请求仍超出安全输入窗口，原始上下文已保留。")
                }
            }
            commitCompactedCandidate(candidate, demotedCount, operation, reportedBefore, reasonCode)
        } catch (failure: Exception) {
            if (failure is RunStopSignal || failure is kotlinx.coroutines.CancellationException || failure is InterruptedException) throw failure
            host.checkActive()
            val failureCode = (failure as? AgentModelFailure)?.code
            if (failureCode?.startsWith("RUN_") == true || failureCode?.startsWith("MODEL_BUDGET_") == true ||
                failureCode?.startsWith("MODEL_COST_") == true || failure.javaClass.simpleName == "ModelBudgetDenied"
            ) throw failure
            val canTryLocalRescue = failureCode != "ANTHROPIC_THINKING_CONTEXT_LOCKED" &&
                failureCode != "PRIVATE_HISTORY_REQUIRES_LOCAL_MODEL" &&
                selection == null && selections.isEmpty()
            if (canTryLocalRescue && force && failureCode == "CONTEXT_NOT_COMPACTABLE") {
                val micro = AgentContextMicroCompactor.microCompact(messages, systemCount, keepRecentToolRounds = 0)
                if (micro.reduced) {
                    commitCompactedCandidate(micro.messages, micro.foldedToolResults, operation, reportedBefore, "MICRO_COMPACTED")
                    return
                }
            }
            if (canTryLocalRescue && !force && !final) {
                // L3 确定性兜底裁剪：自动压缩阶段若摘要模型故障，不让长对话死锁。
                val targetTokens = (budget.usableInputTokens - toolTokens).coerceAtLeast(1_024)
                val fallback = AgentContextMicroCompactor.emergencyFallback(
                    messages = messages,
                    systemCount = systemCount,
                    sensitiveIds = host.sensitiveToolCallIds(),
                    targetInputTokens = targetTokens,
                    runtime = host,
                    operationId = host.operationId,
                )
                if (fallback.reduced) {
                    commitCompactedCandidate(fallback.messages, fallback.foldedToolResults, operation, reportedBefore, "DETERMINISTIC_FALLBACK")
                    return
                }
            }
            host.emit(ContextCompactionUpdate(operation, "failed", reportedBefore, reasonCode = failureCode ?: "CONTEXT_SUMMARY_FAILED"))
            if (!final) throw failure
            // 已完成的回答仍成功交付；完整快照随终态 outbox 保存，不依赖先前检查点写入成功。
            committedSnapshot = createSnapshot(messages)
        }
    }

    private fun commitCompactedCandidate(
        candidate: JSONArray,
        demotedToolResults: Int,
        operation: String,
        reportedBefore: Int,
        reasonCode: String,
    ) {
        lastDemotedToolResults = demotedToolResults
        host.checkActive()
        val wasCompacted = compacted
        compacted = true
        try {
            publishSnapshot(candidate)
        } catch (failure: Exception) {
            compacted = wasCompacted
            throw failure
        }
        val receipt = CompactionReceipt.describe(messages, candidate, demotedToolResults, reasonCode)
        while (messages.length() > 0) messages.remove(messages.length() - 1)
        for (index in 0 until candidate.length()) messages.put(candidate.getJSONObject(index))
        inputTokens = null
        host.emit(ContextCompactionUpdate(operation, ContextCompactionUpdate.PHASE_COMPLETED, reportedBefore, reasonCode = reasonCode, summary = receipt))
    }

    private fun hasCompactableHistory(): Boolean {
        val history = (host.currentSystemCount() until messages.length()).map { messages.getJSONObject(it) }
        return AgentContextCompactor.automaticEnd(history, config.knownContextWindow) != null
    }

    private fun durableHistory(source: JSONArray): List<ConversationMessage> {
        val durable = JSONArray()
        for (index in host.currentSystemCount() until source.length()) {
            val message = source.getJSONObject(index)
            if (!message.optBoolean("_nexo_observation") && !message.optBoolean(PROMPT_INJECTION_MARKER)) {
                durable.put(message)
            }
        }
        return AgentConversationCodec.transcript(durable, 0, host.sensitiveToolCallIds())
    }

}
