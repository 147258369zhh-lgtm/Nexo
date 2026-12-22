package io.github.mangi.nexo.agent.runtime

import android.content.Context
import android.os.Messenger
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunState

/** Construct one durable session and release its ingress and execution resources at terminal commit. */
class RuntimeSessionFactory<R : RuntimeRunHandle<AgentRuntimeSession>>(
    private val context: Context,
    private val runs: RuntimeRunRegistry<R>,
    private val ipc: RuntimeIpcDelivery,
    private val createController: () -> AgentRunController,
    private val requireLocalProcessing: (String) -> Unit,
    private val telemetry: (AgentRuntimeWire.RunRequest, String) -> AgentRunTelemetry,
    private val gateway: () -> AndroidRunGateway,
    private val releaseExecution: (String) -> Unit,
    private val onSlotReleased: () -> Unit,
    private val createRun: (
        AgentRuntimeWire.RunRequest, AgentRuntimeSession, AgentRuntimeWire.IncomingRunRequest?, () -> Unit,
    ) -> R,
) {
    internal fun create(
        request: AgentRuntimeWire.RunRequest,
        replyTo: Messenger?,
        incoming: AgentRuntimeWire.IncomingRunRequest?,
        durableExecution: NexoExecutionRecorder,
        runApplicationApi: NexoRunApplicationApi<R>,
    ): R {
        lateinit var session: AgentRuntimeSession
        val controller = createController()
        controller.bindLocalA2AApproval(request.a2aLocalApproval, request.runId, request.a2aContinuationCount)
        controller.bindA2ASettledCalls(request.a2aSettledCalls)
        val parentConversationId = AgentConversationIdentity.fromHandoff(request.handoff, request.runId)
        val parentTargetId = request.handoff?.let { handoff ->
            if (handoff.source == AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE)
                io.github.mangi.nexo.fork.tasks.scheduledTaskIdFromHandoffPayload(handoff.payload)
            else handoff.payload
        }
        controller.bindConversationId(parentConversationId)
        controller.bindExecutionTargetId(parentTargetId)
        controller.bindRecoverySurface(durableExecution.request.source)
        durableExecution.bindController(controller)
        session = AgentRuntimeSession(
            runId = request.runId,
            approvalReply = replyTo,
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
                    requireLocalProcessing(durableExecution.request.runId.value)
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
            telemetry = telemetry(request, durableExecution.request.projectId.orEmpty()),
            beforeTerminalPublish = {
                try {
                    runs.finish(request.runId, session)?.releaseIncoming()
                } finally {
                    try { releaseExecution("run:${request.runId}") }
                    finally { onSlotReleased() }
                }
            },
        )
        gateway().onLiveEvent(durableExecution.request.runId, RunState.ADMITTED, RunEventType.RUN_ADMITTED)
        return createRun(request, session, incoming) { ipc.sendRequestIngestedTo(replyTo, request.runId) }
    }
}
