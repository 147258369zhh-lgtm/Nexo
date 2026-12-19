package io.github.mangi.nexo.agent.runtime

import android.content.Context
import android.os.Messenger
import io.github.mangi.nexo.application.metrics.RunMetricsActions
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunState

/** Resolves the incoming model configuration and assembles the service's admitted session. */
internal object RuntimeServiceApprovalAndPrep {

    internal class RuntimeConfigUnavailableException : IllegalStateException()

    suspend fun prepareIncomingRequest(
        incoming: AgentRuntimeWire.IncomingRunRequest,
        run: RuntimeServiceRun,
        isNexoProcess: Boolean,
    ): AgentRuntimeWire.RunRequest {
        run.session.controller.throwIfCancelled()
        run.awaitPredecessorsSuspend()
        val request = AgentRuntimeRequestConfigResolver.constrainPresentation(
            AgentRuntimeImageTransfer.materialize(incoming),
            isNexoProcess,
        )
        if (!AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(request, isNexoProcess)) {
            return request
        }
        val runtimeConfig = when {
            !isNexoProcess -> RuntimeConfigRepository.oemRuntimeConfigFor(
                providerId = request.config.providerId,
                authMode = request.config.authMode,
                modelName = request.config.model,
            )
            request.handoff?.source == AgentRuntimeWire.A2A_HANDOFF_SOURCE ->
                NexoModelCatalog.currentPrimaryRuntimeConfig()
            AgentRuntimeRequestConfigResolver.usesDefaultRuntimeConfig(request) ->
                RuntimeConfigRepository.floatingAssistantRuntimeConfig()
            else -> RuntimeConfigRepository.oauthRuntimeConfigFor(
                providerId = request.config.providerId,
                authMode = request.config.authMode,
                modelName = request.config.model,
            )
        } ?: throw RuntimeConfigUnavailableException()
        return AgentRuntimeRequestConfigResolver.applyRuntimeConfig(request, runtimeConfig, isNexoProcess)
    }

    fun buildAdmittedRun(
        context: Context,
        request: AgentRuntimeWire.RunRequest,
        replyTo: Messenger?,
        incoming: AgentRuntimeWire.IncomingRunRequest?,
        durableExecution: NexoExecutionRecorder,
        runApplicationApi: NexoRunApplicationApi<RuntimeServiceRun>,
        runs: RuntimeRunRegistry<RuntimeServiceRun>,
        ipc: RuntimeIpcDelivery,
        onSlotReleased: () -> Unit,
    ): RuntimeServiceRun {
        lateinit var session: AgentRuntimeSession
        val controller = AgentRunController()
        controller.bindLocalA2AApproval(request.a2aLocalApproval, request.runId, request.a2aContinuationCount)
        controller.bindA2ASettledCalls(request.a2aSettledCalls)
        val parentConversationId = AgentConversationIdentity.fromHandoff(request.handoff, request.runId)
        val parentTargetId = request.handoff?.payload
        controller.bindConversationId(parentConversationId)
        controller.bindExecutionTargetId(parentTargetId)
        controller.bindRecoverySurface(durableExecution.request.source)
        durableExecution.bindController(controller)
        session = AgentRuntimeSession(
            runId = request.runId,
            controller = controller,
            executionRequest = durableExecution.request,
            operation = request.operation,
            executionStartRecorder = durableExecution::start,
            checkpointRecorder = durableExecution::saveCheckpoint,
            approvalSuspensionRecorder = { pending, transcript, snapshot ->
                durableExecution.suspendForApproval(pending, transcript, snapshot, request)
            },
            inputRecorder = durableExecution::prepareInput,
            childExecutionFactory = { operation, childSession, budget, childController ->
                childController.bindConversationId(parentConversationId)
                childController.bindExecutionTargetId(parentTargetId)
                childController.bindRecoverySurface(durableExecution.request.source)
                childController.bindRecoveryActorId(childSession)
                runApplicationApi.openChild(
                    durableExecution.request.runId,
                    operation,
                    childSession,
                    AgentRunResourceSettings.childBudget(budget),
                    childController,
                )
            },
            eventSink = { event -> ipc.sendEventTo(replyTo, event) },
            resultSink = { result -> ipc.sendResultTo(replyTo, result) },
            eventRecorder = { event ->
                if (event is AgentEvent.UserSupplementReceived && controller.isOnDeviceOnly) {
                    RecoveredRunInputStore(context).use { it.requireLocalProcessing(durableExecution.request.runId.value) }
                }
                durableExecution.record(event)
            },
            terminalRecorder = { result ->
                try {
                    val receipt = request.handoff?.let { AgentPendingTerminalReceipt.stage(context, it, result) }
                    durableExecution.finish(result, session.controller.isUserCancelled, receipt?.reference)
                } catch (failure: Exception) {
                    AndroidAgentLogger.error("Execution terminal commit failed: type=${failure.safeLogType()}")
                    throw failure
                }
            },
            telemetry = AgentRunTelemetry(
                request,
                projectId = durableExecution.request.projectId.orEmpty(),
                onSnapshot = RunMetricsActions.ingest(context)::record,
                priceResolver = { provider, model -> AgentTokenPriceStore(context).resolve(provider, model) },
            ),
            beforeTerminalPublish = {
                try {
                    runs.finish(request.runId, session)?.releaseIncoming()
                } finally {
                    try { AgentExecutionService.release("run:${request.runId}") }
                    finally { onSlotReleased() }
                }
            },
        )
        runtimeGateway(context).onLiveEvent(durableExecution.request.runId, RunState.ADMITTED, RunEventType.RUN_ADMITTED)
        return RuntimeServiceRun(request, session, incoming) { ipc.sendRequestIngestedTo(replyTo, request.runId) }
    }
}
