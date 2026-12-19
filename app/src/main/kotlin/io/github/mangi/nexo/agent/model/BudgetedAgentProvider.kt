package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Reserves before transport entry and before each compatibility retry's actual request event. */
internal class BudgetedAgentProvider private constructor(private val delegate: AgentProviderClient) : SuspendingAgentProviderClient {
    override val id get() = delegate.id
    override val capabilities get() = delegate.capabilities

    override fun estimateInputTokens(request: ProviderRequest, runController: AgentRunController): Int? {
        // Token counting can itself be a provider request. The caller has a local estimate.
        if (runController.isOnDeviceOnly && !isEmbeddedProvider(request)) return null
        return delegate.estimateInputTokens(request, runController)
    }

    private fun isEmbeddedProvider(request: ProviderRequest): Boolean =
        ProviderClientFactory.isEmbeddedClient(request.effectiveConfig, delegate)

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        if (runController.isOnDeviceOnly && !isEmbeddedProvider(request)) {
            throw AgentModelFailure("ON_DEVICE_MODEL_REQUIRED", false, "本次任务要求仅在本机处理，请选择设备上的内置模型。")
        }
        val localKind = LocalEngineKind.fromProviderId(delegate.id)
        return if (localKind != null) {
            val recordId = request.effectiveConfig.model
            io.github.mangi.nexo.agent.runtime.LocalInferenceScheduling.execute(runController, recordId) {
                runBlocking {
                    NexoLocalEngines.arbiter.acquireForInference(localKind, recordId)
                }
                try {
                    accountModelRequest(request, runController.modelBudget, local = true, onEvent) { bounded, emit ->
                        delegate.complete(bounded, runController, emit)
                    }
                } finally {
                    val wasInterrupted = Thread.interrupted()
                    try {
                        runBlocking(NonCancellable) {
                            NexoLocalEngines.arbiter.releaseAfterInference(localKind, recordId)
                        }
                    } finally {
                        if (wasInterrupted) Thread.currentThread().interrupt()
                    }
                }
            }
        } else {
            accountModelRequest(request, runController.modelBudget, local = false, onEvent) { bounded, emit ->
                delegate.complete(bounded, runController, emit)
            }
        }
    }

    override suspend fun completeSuspend(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        if (runController.isOnDeviceOnly && !isEmbeddedProvider(request)) {
            throw AgentModelFailure("ON_DEVICE_MODEL_REQUIRED", false, "本次任务要求仅在本机处理，请选择设备上的内置模型。")
        }
        val localKind = LocalEngineKind.fromProviderId(delegate.id)
        return if (localKind != null) {
            val recordId = request.effectiveConfig.model
            io.github.mangi.nexo.agent.runtime.LocalInferenceScheduling.executeSuspend(runController, recordId) {
                NexoLocalEngines.arbiter.acquireForInference(localKind, recordId)
                try {
                    accountModelRequest(request, runController.modelBudget, local = true, onEvent) { bounded, emit ->
                        delegate.completeSuspend(bounded, runController, emit)
                    }
                } finally {
                    withContext(NonCancellable) {
                        NexoLocalEngines.arbiter.releaseAfterInference(localKind, recordId)
                    }
                }
            }
        } else {
            accountModelRequest(request, runController.modelBudget, local = false, onEvent) { bounded, emit ->
                delegate.completeSuspend(bounded, runController, emit)
            }
        }
    }

    companion object {
        fun wrap(provider: AgentProviderClient): AgentProviderClient =
            if (provider is BudgetedAgentProvider) provider else BudgetedAgentProvider(provider)
    }
}
