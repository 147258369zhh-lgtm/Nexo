package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentMetricScope
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RunDataBoundary
import org.json.JSONArray

internal class ContextCompactionRuntime(private val controller: AgentRunController) : AgentContextCompactor.Runtime {
    override fun checkActive() = controller.throwIfCancelled()
    override val isOnDeviceOnly get() = controller.isOnDeviceOnly
    override fun origins(history: JSONArray) = RunDataBoundary().apply { recordHistory(history) }.originNames()
    override fun recordHistory(history: JSONArray) = controller.dataBoundary.recordHistory(history)
}

internal fun AgentContextCompactor(
    config: ModelConfig,
    provider: AgentProviderClient,
    controller: AgentRunController,
    roleplay: Boolean = false,
    metricsScope: AgentMetricScope? = null,
    summaryConfig: ModelConfig = config,
    summaryProvider: AgentProviderClient = provider,
    operationId: String = "",
    compactionHookText: String = "",
) = AgentContextCompactor(config.knownContextWindow, operationId, ContextCompactionRuntime(controller)) { sensitive ->
    AgentContextSummarizer(
        config = if (sensitive) config else summaryConfig,
        provider = if (sensitive) provider else summaryProvider,
        controller = controller,
        roleplay = roleplay,
        metricsScope = metricsScope,
        summaryTargetContextWindow = config.knownContextWindow,
        compactionHookText = compactionHookText,
    )
}
