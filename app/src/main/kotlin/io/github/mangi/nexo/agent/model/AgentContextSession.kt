package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRunController
import org.json.JSONArray

/** 管理可替换的模型上下文；持久快照先提交，运行 transcript 始终追加。 */
internal class AgentContextSession(
    private val config: AgentModelClient.ModelConfig,
    private val messages: JSONArray,
    systemCount: Int,
    private val operationId: String,
    private val provider: AgentProviderClient,
    private val runController: AgentRunController,
    private val sensitiveIds: () -> Set<String>,
    private val onEvent: (AgentEvent) -> Unit,
    private val onContextSnapshot: (AgentContextSnapshot) -> Unit,
    private val transcriptSize: () -> Int = { 0 },
    private val roleplay: Boolean = false,
    private val metricsScope: io.github.mangi.nexo.agent.runtime.AgentMetricScope? = null,
    private val compactionConfig: AgentModelClient.ModelConfig = config,
    private val compactionProvider: AgentProviderClient = provider,
    private val currentSystemCount: () -> Int = { systemCount },
    private val compactionHookText: String = "",
) {
    private val budget = ContextBudgetPolicy.forCompaction(config.knownContextWindow)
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
        onContextSnapshot(snapshot)
        committedSnapshot = snapshot
    }

    private fun createSnapshot(candidate: JSONArray): AgentContextSnapshot {
        val history = durableHistory(candidate)
        return AgentContextSnapshot(
            operationId = operationId,
            messages = history,
            coveredUserTurns = history.sumOf { it.compactedUserTurns },
            consumedUserTurns = consumedUserTurns,
            consumedSupplementCount = consumedSupplementCount,
            consumedTranscriptMessages = transcriptSize(),
            estimatedInputTokens = ContextBudgetPolicy.estimateMessages(AssistantScreenContextProjection.project(candidate)),
            usableInputBudgetTokens = budget.usableInputTokens,
            outputReserveTokens = budget.outputReserveTokens,
            demotedToolResults = lastDemotedToolResults,
        )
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
        val toolTokens = ContextBudgetPolicy.estimateTextTokens(tools.toString())
        val localEstimate = ContextBudgetPolicy.estimateMessages(AssistantScreenContextProjection.project(messages)) + toolTokens
        val providerEstimate = if (before == null && !force && config.autoCompactionEnabled && config.knownContextWindow != null) {
            try {
                provider.estimateInputTokens(ProviderRequest(config, messages, tools), runController)
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException || failure is InterruptedException) throw failure
                runController.throwIfCancelled()
                null
            }
        } else null
        // A third-party tokenizer estimate cannot weaken the existing conservative window check.
        val estimatedBefore = maxOf(localEstimate, providerEstimate ?: 0)
        val shouldCompact = force || (
            config.autoCompactionEnabled &&
                ContextBudgetPolicy.shouldCompact(budget, before, estimatedBefore)
            )
        // Embedded runtimes enforce a deterministic suffix fit on every request. Re-running the
        // same small model to summarize its window adds a slow prefill + generation round and can
        // itself overflow on 4K devices. For manual compaction, run zero-cost L1 micro-compaction
        // instead of silently returning with no user feedback.
        if (shouldCompact && provider.id in EMBEDDED_LOCAL_PROVIDERS) {
            if (!force) return
            val operation = java.util.UUID.randomUUID().toString()
            val reportedBefore = before ?: estimatedBefore
            val micro = AgentContextMicroCompactor.microCompact(messages, currentSystemCount(), keepRecentToolRounds = 1)
            if (micro.reduced) {
                onEvent(AgentEvent.ContextCompaction(operation, AgentEvent.ContextCompaction.PHASE_STARTED, reportedBefore))
                commitCompactedCandidate(micro.messages, micro.foldedToolResults, operation, reportedBefore, "MICRO_COMPACTED")
                return
            }
            val failure = AgentModelFailure(
                "CONTEXT_NOT_COMPACTABLE",
                false,
                "端侧内置模型当前没有可折叠的超长旧工具输出，发送时会自动按本地窗口裁剪。",
            )
            onEvent(AgentEvent.ContextCompaction(operation, "failed", reportedBefore, reasonCode = failure.code))
            if (!final) throw failure
            committedSnapshot = createSnapshot(messages)
            return
        }
        // A first prompt (including automatic screen observations) has no completed
        // history to summarize. Let the provider validate that request rather than
        // reporting a failed compression operation that could never reduce it.
        if (shouldCompact && !force && !hasCompactableHistory()) {
            val micro = AgentContextMicroCompactor.microCompact(messages, currentSystemCount())
            if (micro.reduced) {
                val operation = java.util.UUID.randomUUID().toString()
                val reportedBefore = before ?: estimatedBefore
                onEvent(AgentEvent.ContextCompaction(operation, AgentEvent.ContextCompaction.PHASE_STARTED, reportedBefore))
                commitCompactedCandidate(micro.messages, micro.foldedToolResults, operation, reportedBefore, "MICRO_COMPACTED")
            }
            return
        }
        if (!shouldCompact) {
            try {
                publishSnapshot()
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException || failure is InterruptedException) throw failure
                runController.throwIfCancelled()
                if (!final) throw failure
                committedSnapshot = createSnapshot(messages)
                onEvent(AgentEvent.ContextCompaction(operationId, "failed", before,
                    reasonCode = "CONTEXT_CHECKPOINT_FAILED"))
            }
            return
        }
        val operation = java.util.UUID.randomUUID().toString()
        val reportedBefore = before ?: estimatedBefore
        onEvent(AgentEvent.ContextCompaction(operation, AgentEvent.ContextCompaction.PHASE_STARTED, reportedBefore))
        val systemCount = currentSystemCount()
        try {
            // L1 零成本微压缩：自动压缩时先折叠旧工具超长输出，已回到安全阈值以下则免调摘要模型。
            if (!force && selection == null && selections.isEmpty()) {
                val micro = AgentContextMicroCompactor.microCompact(messages, systemCount)
                if (micro.reduced && micro.tokensAfter + toolTokens < budget.triggerInputTokens) {
                    commitCompactedCandidate(micro.messages, micro.foldedToolResults, operation, reportedBefore, "MICRO_COMPACTED")
                    return
                }
            }
            val compactor = AgentContextCompactor(
                config = config,
                provider = provider,
                controller = runController,
                roleplay = roleplay,
                metricsScope = metricsScope,
                summaryConfig = compactionConfig,
                summaryProvider = compactionProvider,
                operationId = operationId,
                compactionHookText = compactionHookText,
            )
            // UI selections are relative to persisted conversation history; provider system
            // messages are prepended here and must never be user-selectable.
            var candidate = if (selections.isNotEmpty()) {
                val absoluteRanges = selections.map { (it.first + systemCount)..(it.last + systemCount) }
                compactor.compactMultiple(messages, systemCount, sensitiveIds(), absoluteRanges)
            } else {
                val absoluteSelection = selection?.let { (it.first + systemCount)..(it.last + systemCount) }
                compactor.compact(messages, systemCount, sensitiveIds(), absoluteSelection)
            }
            var demotedCount = compactor.lastDemotedToolResults
            var reasonCode = if (compactor.summaryFallbackUsed) "FALLBACK_TO_CHAT_MODEL" else ""
            var candidateTokens = ContextBudgetPolicy.estimateMessages(AssistantScreenContextProjection.project(candidate))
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
                        sensitiveIds = sensitiveIds(),
                        targetInputTokens = targetTokens,
                        controller = runController,
                        operationId = operationId,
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
            if (failure is kotlinx.coroutines.CancellationException || failure is InterruptedException) throw failure
            runController.throwIfCancelled()
            val failureCode = (failure as? AgentModelFailure)?.code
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
                    sensitiveIds = sensitiveIds(),
                    targetInputTokens = targetTokens,
                    controller = runController,
                    operationId = operationId,
                )
                if (fallback.reduced) {
                    commitCompactedCandidate(fallback.messages, fallback.foldedToolResults, operation, reportedBefore, "DETERMINISTIC_FALLBACK")
                    return
                }
            }
            onEvent(AgentEvent.ContextCompaction(operation, "failed", reportedBefore,
                reasonCode = failureCode ?: "CONTEXT_SUMMARY_FAILED"))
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
        runController.throwIfCancelled()
        val wasCompacted = compacted
        compacted = true
        try {
            publishSnapshot(candidate)
        } catch (failure: Exception) {
            compacted = wasCompacted
            throw failure
        }
        while (messages.length() > 0) messages.remove(messages.length() - 1)
        for (index in 0 until candidate.length()) messages.put(candidate.getJSONObject(index))
        inputTokens = null
        onEvent(AgentEvent.ContextCompaction(
            operation,
            AgentEvent.ContextCompaction.PHASE_COMPLETED,
            reportedBefore,
            reasonCode = reasonCode,
        ))
    }

    private fun hasCompactableHistory(): Boolean {
        val history = (currentSystemCount() until messages.length()).map { messages.getJSONObject(it) }
        return AgentContextCompactor.automaticEnd(history, config.knownContextWindow) != null
    }

    private fun durableHistory(source: JSONArray): List<AgentModelClient.ConversationMessage> {
        val durable = JSONArray()
        for (index in currentSystemCount() until source.length()) {
            val message = source.getJSONObject(index)
            if (!message.optBoolean("_nexo_observation") && !message.optBoolean(PROMPT_INJECTION_MARKER)) {
                durable.put(message)
            }
        }
        return AgentConversationCodec.transcript(durable, 0, sensitiveIds())
    }

    private companion object {
        val EMBEDDED_LOCAL_PROVIDERS = setOf(
            LiteRtLmAgentProvider.id,
            LlamaCppAgentProvider.id,
            MnnAgentProvider.id,
        )
    }

}
