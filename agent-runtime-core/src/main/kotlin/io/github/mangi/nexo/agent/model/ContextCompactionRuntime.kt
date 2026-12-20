package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentMetricScope
import io.github.mangi.nexo.agent.runtime.RunDataBoundary
import org.json.JSONArray

internal class ContextCompactionRuntime(private val controller: ModelRunControl) : AgentContextCompactor.Runtime {
    override fun checkActive() = controller.throwIfCancelled()
    override val isOnDeviceOnly get() = controller.isOnDeviceOnly
    override fun origins(history: JSONArray) = RunDataBoundary().apply { recordHistory(history) }.originNames()
    override fun recordHistory(history: JSONArray) = controller.dataBoundary.recordHistory(history)
}

fun <C : ModelRunControl> AgentContextCompactor(
    config: ModelConfig,
    provider: ModelProvider<C>,
    controller: C,
    roleplay: Boolean = false,
    metricsScope: AgentMetricScope? = null,
    summaryConfig: ModelConfig? = config,
    summaryProvider: ModelProvider<C> = provider,
    operationId: String = "",
    compactionHookText: String = "",
) = AgentContextCompactor(config.knownContextWindow, operationId, ContextCompactionRuntime(controller)) { sensitive ->
    val selectedConfig = if (sensitive) config else summaryConfig
    val selectedProvider = if (sensitive) provider else summaryProvider
    if (selectedConfig == null || LocalEngineKind.fromProviderId(selectedProvider.id) != null) {
        throw AgentModelFailure("AUXILIARY_MODEL_UNAVAILABLE", false, "摘要模型不可用。")
    }
    AgentContextSummarizer(
        config = selectedConfig,
        provider = selectedProvider,
        controller = controller,
        roleplay = roleplay,
        metricsScope = metricsScope,
        summaryTargetContextWindow = config.knownContextWindow,
        compactionHookText = compactionHookText,
    )
}
