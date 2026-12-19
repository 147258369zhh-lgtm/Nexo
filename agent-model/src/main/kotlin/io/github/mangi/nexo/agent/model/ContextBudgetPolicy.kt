package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.repository.RuntimeLimitsProvider
import io.github.mangi.nexo.agent.model.AgentModelContextBudget
import io.github.mangi.nexo.agent.model.AgentModelContextBudgetPolicy
import org.json.JSONArray

/** Use the active compaction threshold for both persisted and in-flight messages. */
object ContextBudgetPolicy {
    const val UNKNOWN_WINDOW_FALLBACK_TOKENS = AgentModelContextBudgetPolicy.UNKNOWN_WINDOW_FALLBACK_TOKENS
    const val IMAGE_INPUT_ESTIMATE_TOKENS = AgentModelContextBudgetPolicy.IMAGE_INPUT_ESTIMATE_TOKENS

    fun of(contextWindow: Int?): AgentModelContextBudget? = AgentModelContextBudgetPolicy.of(
        contextWindow,
        RuntimeLimitsProvider.current().compactionThresholdPercent,
    )

    fun forCompaction(contextWindow: Int?): AgentModelContextBudget = AgentModelContextBudgetPolicy.forCompaction(
        contextWindow,
        RuntimeLimitsProvider.current().compactionThresholdPercent,
    )

    fun estimateTextTokens(text: String): Int = AgentModelContextBudgetPolicy.estimateTextTokens(text)

    fun currentThresholdPercent(): Int = RuntimeLimitsProvider.current().compactionThresholdPercent

    fun estimateImages(count: Int): Int = AgentModelContextBudgetPolicy.estimateImages(count)

    fun estimateMessages(messages: JSONArray, startIndex: Int = 0): Int =
        AgentModelContextBudgetPolicy.estimateMessages(messages, startIndex)

    fun estimateMessages(messages: List<ConversationMessage>) = ConversationBudget.estimateMessages(messages)

    fun shouldCompact(
        budget: AgentModelContextBudget?,
        observedInputTokens: Int?,
        estimatedInputTokens: Int,
    ): Boolean = AgentModelContextBudgetPolicy.shouldCompact(budget, observedInputTokens, estimatedInputTokens)

}
