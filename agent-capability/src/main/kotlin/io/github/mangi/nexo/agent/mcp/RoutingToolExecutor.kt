package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.agent.capability.CapabilityToolProvider
import io.github.mangi.nexo.agent.model.AgentToolProtocol

class RoutingToolExecutor(
    private val local: AgentToolProtocol.ToolExecutor,
    private val providers: List<CapabilityToolProvider>,
) : AgentToolProtocol.ToolExecutor, AutoCloseable {
    override suspend fun execute(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult =
        providers.firstOrNull { it.contains(toolCall.name) }?.execute(toolCall)
            ?: local.execute(toolCall)

    override fun close() {
        providers.forEach { provider -> runCatching { provider.close() } }
        (local as? AutoCloseable)?.let { runCatching { it.close() } }
    }
}
