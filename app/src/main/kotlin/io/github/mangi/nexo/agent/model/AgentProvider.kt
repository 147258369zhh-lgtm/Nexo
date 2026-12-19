package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController

internal interface AgentProviderClient : ModelProvider<AgentRunController> {
    override suspend fun completeSummary(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse = BudgetedAgentProvider.wrap(this).completeSuspend(request, runController, onEvent)
}

internal interface SuspendingAgentProviderClient :
    AgentProviderClient, SuspendingModelProvider<AgentRunController>
