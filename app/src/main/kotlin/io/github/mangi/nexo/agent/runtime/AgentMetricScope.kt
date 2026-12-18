package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.ModelConfig

/** Execution-owned callbacks. They carry structured events only; a child never re-enters root usage. */
internal class AgentMetricScope(
    private val onEvent: (AgentEvent) -> Unit,
    private val onFinish: (Boolean, Boolean) -> Unit,
    private val onChild: (String, ModelConfig, Int?, String) -> AgentMetricScope?,
) {
    fun accept(event: AgentEvent) { onEvent(event) }
    fun finish(ok: Boolean, cancelled: Boolean = false) { onFinish(ok, cancelled) }
    fun child(kind: String, config: ModelConfig, parentRound: Int? = null, toolCallId: String = "") =
        onChild(kind, config, parentRound, toolCallId)
}
