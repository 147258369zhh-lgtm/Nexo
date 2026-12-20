package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.RunLifecycle
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Reserves before transport entry and before each compatibility retry's actual request event. */
abstract class MeteredModelProvider<C : RunLifecycle>(
    private val delegate: ModelProvider<C>,
    private val isEmbedded: (ModelConfig) -> Boolean,
    private val schedule: (C, String, () -> ProviderResponse) -> ProviderResponse,
    private val scheduleSuspend: suspend (C, String, suspend () -> ProviderResponse) -> ProviderResponse,
    private val arbiter: () -> LocalEngineSlotArbiter,
) : SuspendingModelProvider<C> {
    override val id get() = delegate.id
    override val capabilities get() = delegate.capabilities

    override fun estimateInputTokens(request: ProviderRequest, runController: C): Int? {
        // Token counting can itself be a provider request. The caller has a local estimate.
        if (runController.isOnDeviceOnly && !isEmbeddedProvider(request)) return null
        return delegate.estimateInputTokens(request, runController)
    }

    private fun isEmbeddedProvider(request: ProviderRequest): Boolean = isEmbedded(request.effectiveConfig)

    private fun checkBoundary(request: ProviderRequest, runController: C) {
        if (runController.isOnDeviceOnly && !isEmbeddedProvider(request)) {
            throw AgentModelFailure("ON_DEVICE_MODEL_REQUIRED", false, "本次任务要求仅在本机处理，请选择设备上的内置模型。")
        }
    }

    override fun complete(
        request: ProviderRequest,
        runController: C,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        checkBoundary(request, runController)
        val localKind = LocalEngineKind.fromProviderId(delegate.id)
        return if (localKind != null) {
            val recordId = request.effectiveConfig.model
            schedule(runController, recordId) {
                runBlocking {
                    arbiter().acquireForInference(localKind, recordId)
                }
                try {
                    accountModelRequest(request, runController.modelBudget, local = true, onEvent) { bounded, emit ->
                        delegate.complete(bounded, runController, emit)
                    }
                } finally {
                    val wasInterrupted = Thread.interrupted()
                    try {
                        runBlocking(NonCancellable) {
                            arbiter().releaseAfterInference(localKind, recordId)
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
        runController: C,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        checkBoundary(request, runController)
        val localKind = LocalEngineKind.fromProviderId(delegate.id)
        return if (localKind != null) {
            val recordId = request.effectiveConfig.model
            scheduleSuspend(runController, recordId) {
                arbiter().acquireForInference(localKind, recordId)
                try {
                    accountModelRequest(request, runController.modelBudget, local = true, onEvent) { bounded, emit ->
                        delegate.completeSuspend(bounded, runController, emit)
                    }
                } finally {
                    withContext(NonCancellable) {
                        arbiter().releaseAfterInference(localKind, recordId)
                    }
                }
            }
        } else {
            accountModelRequest(request, runController.modelBudget, local = false, onEvent) { bounded, emit ->
                delegate.completeSuspend(bounded, runController, emit)
            }
        }
    }
}
