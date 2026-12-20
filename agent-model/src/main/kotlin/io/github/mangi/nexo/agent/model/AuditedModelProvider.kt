package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.prompt.PromptAssemblyAuditStore
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection

/** Publishes the projected schemas and records confirmed memory use only after provider success. */
class AuditedModelProvider<C : ModelCallControl>(
    private val provider: ModelProvider<C>,
    private val publication: ModelRequestPublication,
    private val promptInjection: ResolvedPromptInjection,
    private val promptScope: PromptRunScope,
    private val operationId: String,
    private val compactOnly: Boolean,
    private val rewriteReply: Boolean,
    private val thresholdPercent: () -> Int,
    private val audit: PromptAssemblyAuditStore,
    private val confirmUsage: ((String, ConfirmedPromptUsage) -> Unit)?,
    private val dynamicTail: ((ProviderRequest) -> String)? = null,
    private val observeProviderEvent: (ProviderEvent) -> Unit = {},
) : SuspendingModelProvider<C>, ModelProvider<C> by provider {
    private val domains = DomainToolProjection()

    private fun projectAndAudit(request: ProviderRequest): ProviderRequest {
        val tail = if (request.purpose == ProviderRequestPurpose.CHAT) dynamicTail?.invoke(request) else null
        val withTail = ModelRequestProjector.withDynamicTail(request, tail)
        val projected = ModelRequestProjector.forRequest(
            withTail,
            promptInjection,
            thresholdPercent(),
        )
        if (!compactOnly) runCatching {
            audit.record(
                operationId, promptScope, projected, promptInjection,
            )
        }
        return projected
    }

    private fun recordConfirmedUsage(request: ProviderRequest) {
        if (compactOnly || rewriteReply) return
        runCatching {
            confirmUsage?.invoke(operationId, ConfirmedPromptUsage(
                model = request.effectiveConfig.model,
                purpose = request.purpose,
                embeddedLocalModel = request.effectiveConfig.isEmbeddedLocalTextModel(),
                hasCustomBody = request.effectiveConfig.extraBodyJson.isNotBlank() ||
                    request.effectiveConfig.customBody.isNotEmpty(),
                messages = request.messages,
            ))
        }
    }

    // This path already delegates to a metered provider. Keep the audit and reserve only once.
    override suspend fun completeSummary(
        request: ProviderRequest, runController: C, onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse = completeSuspend(request, runController, onEvent)

    override fun complete(
        request: ProviderRequest, runController: C, onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        return publication.publish(projectAndAudit(request), onEvent, ::recordConfirmedUsage) { projected, emit ->
            val wire = domains.project(projected)
            wire.decode(provider.complete(wire.request, runController) { event ->
                observeProviderEvent(event)
                emit(event)
            })
        }
    }

    override suspend fun completeSuspend(
        request: ProviderRequest, runController: C, onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        return publication.publish(projectAndAudit(request), onEvent, ::recordConfirmedUsage) { projected, emit ->
            val wire = domains.project(projected)
            wire.decode(provider.completeSuspend(wire.request, runController) { event ->
                observeProviderEvent(event)
                emit(event)
            })
        }
    }
}
