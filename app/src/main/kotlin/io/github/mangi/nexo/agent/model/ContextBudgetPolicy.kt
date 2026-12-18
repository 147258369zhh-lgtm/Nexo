package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.repository.AgentRuntimeLimitsStore
import io.github.mangi.nexo.agent.model.AgentModelContextBudget
import io.github.mangi.nexo.agent.model.AgentModelContextBudgetPolicy
import org.json.JSONArray

internal typealias ContextBudget = AgentModelContextBudget

/** App adapter supplies the active runtime limit and bridges the Agent conversation message. */
internal object ContextBudgetPolicy {
    const val UNKNOWN_WINDOW_FALLBACK_TOKENS = AgentModelContextBudgetPolicy.UNKNOWN_WINDOW_FALLBACK_TOKENS
    const val IMAGE_INPUT_ESTIMATE_TOKENS = AgentModelContextBudgetPolicy.IMAGE_INPUT_ESTIMATE_TOKENS

    fun of(contextWindow: Int?): ContextBudget? = AgentModelContextBudgetPolicy.of(
        contextWindow,
        AgentRuntimeLimitsStore.current().compactionThresholdPercent,
    )

    fun forCompaction(contextWindow: Int?): ContextBudget = AgentModelContextBudgetPolicy.forCompaction(
        contextWindow,
        AgentRuntimeLimitsStore.current().compactionThresholdPercent,
    )

    fun estimateTextTokens(text: String): Int = AgentModelContextBudgetPolicy.estimateTextTokens(text)

    fun currentThresholdPercent(): Int = AgentRuntimeLimitsStore.current().compactionThresholdPercent

    fun estimateImages(count: Int): Int = AgentModelContextBudgetPolicy.estimateImages(count)

    fun estimateMessages(messages: JSONArray, startIndex: Int = 0): Int =
        AgentModelContextBudgetPolicy.estimateMessages(messages, startIndex)

    fun estimateMessages(messages: List<ConversationMessage>) = ConversationBudget.estimateMessages(messages)

    fun shouldCompact(
        budget: ContextBudget?,
        observedInputTokens: Int?,
        estimatedInputTokens: Int,
    ): Boolean = AgentModelContextBudgetPolicy.shouldCompact(budget, observedInputTokens, estimatedInputTokens)

}
