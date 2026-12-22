package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentBillingTokens
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.agent.runtime.mergeCumulative

/** Pair visible output counters with the first and last text delta of one transport attempt.
 * Chunks are not tokens. A hosted tool or interleaved reasoning breaks the time window. */
internal class GenerationWindow(private val nanoTime: () -> Long = System::nanoTime) {
    private var firstNs = 0L
    private var lastNs = 0L
    private var samples = 0
    private var thinking = false
    private var interrupted = false
    private var usage = AgentTokenUsage()

    fun observe(event: ProviderEvent) {
        when (event) {
            ProviderEvent.RequestStarted -> {
                samples = 0
                thinking = false
                interrupted = false
                usage = AgentTokenUsage()
            }
            is ProviderEvent.Usage -> usage = usage.mergeCumulative(event.usage)
            is ProviderEvent.HostedToolStarted, is ProviderEvent.HostedToolFinished -> interrupted = true
            is ProviderEvent.BlockStart -> if (event.kind == AssistantBlockKind.TOOL_CALL) interrupted = true
            is ProviderEvent.BlockDelta -> if (event.delta.isNotEmpty()) when (event.kind) {
                AssistantBlockKind.TOOL_CALL -> interrupted = true
                AssistantBlockKind.THINKING -> {
                    thinking = true
                    if (samples > 0) interrupted = true
                }
                AssistantBlockKind.TEXT -> {
                    lastNs = nanoTime()
                    if (samples++ == 0) firstNs = lastNs
                }
            }
            else -> Unit
        }
    }

    fun tokensPerSecond(): Double? {
        val interval = lastNs - firstNs
        // Short, buffered bursts do not establish a reliable rate.
        if (samples < 2 || interrupted || interval < 200_000_000L || (usage.toolUseTokens ?: 0) > 0) return null
        val output = usage.outputTokens ?: return null
        val reasoning = usage.reasoningTokens ?: 0
        val visible = when (usage.billingBasis) {
            AgentBillingTokens.GEMINI_INTERACTIONS -> output
            AgentBillingTokens.OPENAI, AgentBillingTokens.ANTHROPIC ->
                if (thinking && reasoning == 0) return null else output - reasoning
            AgentBillingTokens.UNKNOWN -> if (thinking || reasoning > 0) return null else output
            else -> return null
        }
        return visible.takeIf { it > 0 }?.let { it * 1e9 / interval }
    }
}
