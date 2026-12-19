package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentMetricScope
import org.json.JSONArray

/** Connects provider calls, context boundaries and snapshot publication for one run. */
fun <C : ModelRunControl> createAgentContextSession(
    config: ModelConfig,
    messages: JSONArray,
    systemCount: Int,
    operationId: String,
    provider: ModelProvider<C>,
    runController: C,
    sensitiveIds: () -> Set<String>,
    onEvent: (AgentEvent) -> Unit,
    onContextSnapshot: (AgentContextSnapshot) -> Unit,
    transcriptSize: () -> Int = { 0 },
    roleplay: Boolean = false,
    metricsScope: AgentMetricScope? = null,
    compactionConfig: ModelConfig? = config,
    compactionProvider: ModelProvider<C> = provider,
    currentSystemCount: () -> Int = { systemCount },
    compactionHookText: String = "",
): AgentContextSession {
    val runId = operationId
    val currentCount = currentSystemCount
    val transcriptCount = transcriptSize
    val readSensitiveIds = sensitiveIds
    val checkpoint = onContextSnapshot
    val publishEvent = onEvent
    return AgentContextSession(
        config,
        messages,
        systemCount,
        object : AgentContextSession.Host {
            private val runtime = ContextCompactionRuntime(runController)
            override val budget = ContextBudgetPolicy.forCompaction(config.knownContextWindow)
            override val operationId = runId
            override val embeddedProvider = provider.id in setOf(
                LocalEngineKind.CLIENT_LITERT,
                LocalEngineKind.CLIENT_GGUF,
                LocalEngineKind.CLIENT_MNN,
            )
            override fun checkActive() = runtime.checkActive()
            override val isOnDeviceOnly get() = runtime.isOnDeviceOnly
            override fun origins(history: JSONArray) = runtime.origins(history)
            override fun recordHistory(history: JSONArray) = runtime.recordHistory(history)
            override fun sensitiveToolCallIds() = readSensitiveIds()
            override fun currentSystemCount() = currentCount()
            override fun transcriptSize() = transcriptCount()
            override fun publishSnapshot(snapshot: AgentContextSnapshot) = checkpoint(snapshot)
            override fun estimateProviderInputTokens(messages: JSONArray, tools: JSONArray) =
                provider.estimateInputTokens(ProviderRequest(config, messages, tools), runController)
            override fun createCompactor() = AgentContextCompactor(
                config = config,
                provider = provider,
                controller = runController,
                roleplay = roleplay,
                metricsScope = metricsScope,
                summaryConfig = compactionConfig ?: throw AgentModelFailure(
                    "AUXILIARY_MODEL_UNAVAILABLE", false, "压缩模型和辅助模型均不可用，未调用聊天主模型。",
                ),
                summaryProvider = compactionProvider,
                operationId = runId,
                compactionHookText = compactionHookText,
            )
            override fun emit(update: ContextCompactionUpdate) {
                publishEvent(
                    AgentEvent.ContextCompaction(
                        operationId = update.operationId,
                        phase = update.phase,
                        tokensBefore = update.tokensBefore,
                        tokensAfter = update.tokensAfter,
                        reasonCode = update.reasonCode,
                        summary = update.summary,
                    ),
                )
            }
        },
    )
}
