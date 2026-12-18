package io.github.mangi.nexo.agent.model

internal typealias LongMessagePromptOptimizationResult = AgentModelLongMessagePromptOptimizationResult

internal object LongMessagePromptOptimization {
    const val INSTRUCTION = AgentModelLongMessagePromptOptimization.INSTRUCTION

    internal fun requiresLocalProcessing(text: String): Boolean =
        AgentModelLongMessagePromptOptimization.requiresLocalProcessing(text)

    suspend fun prepare(
        originalText: String,
        enabled: Boolean,
        threshold: Int,
        previousAttempted: Boolean,
        previousOptimizedPrompt: String?,
        composePrompt: (String) -> String,
        optimize: suspend (String) -> String,
        ensureActive: () -> Unit,
    ): LongMessagePromptOptimizationResult = AgentModelLongMessagePromptOptimization.prepare(
        originalText = originalText,
        enabled = enabled,
        threshold = threshold,
        previousAttempted = previousAttempted,
        previousOptimizedPrompt = previousOptimizedPrompt,
        composePrompt = composePrompt,
        optimize = optimize,
        ensureActive = ensureActive,
    )

    internal fun characterCount(text: String): Int =
        AgentModelLongMessagePromptOptimization.characterCount(text)
}
