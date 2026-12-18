package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.prompt.PromptInjectionConfig
import io.github.mangi.nexo.agent.prompt.PromptInjectionResolver
import io.github.mangi.nexo.agent.prompt.PromptMacroContext
import io.github.mangi.nexo.agent.prompt.PromptModel
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection

/** A malformed saved scope or template must not prevent the underlying model request. */
object ModelPromptInjectionResolver {
    fun resolve(
        loadConfig: () -> PromptInjectionConfig,
        model: PromptModel,
        scope: PromptRunScope,
        macros: PromptMacroContext,
        latestUserText: String,
        turnCount: Int,
        onSkippedScopes: (List<String>) -> Unit = {},
    ): ResolvedPromptInjection = try {
        val resolved = PromptInjectionResolver.resolve(loadConfig(), model, scope, macros, latestUserText, turnCount)
        if (resolved.skippedScopes.isNotEmpty()) runCatching { onSkippedScopes(resolved.skippedScopes) }
        resolved
    } catch (cancelled: kotlin.coroutines.cancellation.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Unreadable preferences and malformed templates both skip this optional injection.
        ResolvedPromptInjection()
    }
}
