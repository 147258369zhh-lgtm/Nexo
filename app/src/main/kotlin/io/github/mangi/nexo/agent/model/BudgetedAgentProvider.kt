package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.LocalInferenceScheduling

internal class BudgetedAgentProvider private constructor(delegate: AgentProviderClient) :
    MeteredModelProvider<AgentRunController>(
        delegate = delegate,
        isEmbedded = { config -> ProviderClientFactory.isEmbeddedClient(config, delegate) },
        schedule = { controller, id, call -> LocalInferenceScheduling.execute(controller, id, call) },
        scheduleSuspend = { controller, id, call -> LocalInferenceScheduling.executeSuspend(controller, id, call) },
        arbiter = { NexoLocalEngines.arbiter },
    ), SuspendingAgentProviderClient {
    companion object {
        fun wrap(provider: AgentProviderClient): AgentProviderClient =
            if (provider is BudgetedAgentProvider || provider is GatewayClient) provider else BudgetedAgentProvider(provider)
    }
}
