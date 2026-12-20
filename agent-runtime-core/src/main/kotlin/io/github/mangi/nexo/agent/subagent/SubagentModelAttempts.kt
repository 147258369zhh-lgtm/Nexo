package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.model.AgentModelFallbackPolicy
import io.github.mangi.nexo.agent.model.AgentModelResponse
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.ModelFallbackProgress
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import kotlinx.coroutines.CancellationException

suspend fun runSubagentModels(
    subagentConfig: ModelConfig,
    fallbackConfigsProvider: suspend (ModelConfig) -> List<ModelConfig>,
    cancelled: () -> Boolean,
    complete: suspend (ModelConfig, ModelFallbackProgress) -> AgentModelResponse.Text,
): AgentModelResponse.Text {
    val fallbackModels = runCatching { fallbackConfigsProvider(subagentConfig) }.getOrDefault(emptyList())
        .map { fb -> fb.copy(systemPrompt = subagentConfig.systemPrompt, subagentTools = false, supportsSearchSuggestions = false) }
    val candidateAttempts = listOf(subagentConfig) + fallbackModels
    for ((idx, attemptConfig) in candidateAttempts.withIndex()) {
        val progress = ModelFallbackProgress()
        try {
            return complete(attemptConfig, progress)
        } catch (err: Exception) {
            if (err is CancellationException || err is RunSuspendedForApprovalException) throw err
            val canRetryNext = idx < candidateAttempts.lastIndex && !cancelled() &&
                progress.canRestart && AgentModelFallbackPolicy.canTryNextOrderedModel(err)
            if (!canRetryNext) throw err
        }
    }
    error("Subagent completed without response")
}
