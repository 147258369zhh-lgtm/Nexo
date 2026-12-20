package io.github.mangi.nexo.agent.runtime

import android.content.Context
import android.os.Handler
import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.core.safeLogType
import kotlinx.coroutines.CoroutineScope

/** Owns the run claim and terminal persistence boundary around service-side execution. */
class RuntimeServiceExecution<R : RuntimeRunHandle<AgentRuntimeSession>>(
    private val context: Context,
    private val logger: AgentLogger,
    private val approvals: RuntimeApprovalSuspensions,
    private val dispatchDecision: suspend (AgentRuntimeWire.ApprovalDecisionPayload) -> Boolean,
    private val execute: suspend (R) -> RuntimeExecutionOutcome<*>,
    private val onSuspended: (R) -> Unit,
    private val onTerminal: (R, AgentRuntimeWire.RunResult, CompletedRunContext?) -> Unit,
    private val serviceScope: CoroutineScope,
    private val mainHandler: Handler,
    private val ipc: RuntimeServiceIpcSupport<R>,
    private val runs: RuntimeRunRegistry<R>,
    private val isStopped: () -> Boolean,
    private val onKeepScreenChanged: () -> Unit,
) {
    private val scopes = RuntimeScopes(serviceScope)

    fun failBeforeExecution(run: R, message: String) {
        if (!run.claimExecution()) return
        run.releaseIncoming()
        val result = AgentRuntimeWire.RunResult(
            run.runId, false, "", message,
            operation = run.request.operation, rewriteTargetMessageId = run.request.rewriteTargetMessageId,
        )
        ipc.dispatchResultIoSuspend {
            run.session.completeSuspend(result) { publishResult ->
                try {
                    ipc.persistRunArtifacts(run.snapshotRequest(), publishResult, emptyList())
                } catch (failure: Exception) {
                    if (failure is kotlinx.coroutines.CancellationException ||
                        failure is io.github.zhh_lgtm.nexo.run.RunStopSignal) throw failure
                    logger.error("Agent runtime preparation result persistence failed: type=${failure.safeLogType()}")
                }
            }
        }
    }

    internal fun launchClaimed(run: R): Boolean {
        if (!runs.contains(run) || !run.claimExecution()) return false
        val scope = scopes.acquire(run.conversationId, run.runId)
        val binding = run.session.controller.register { mainHandler.post(onKeepScreenChanged) }
        return scope.launchClaimedRun(run, AutoCloseable {
            binding.close()
            scope.close()
        }) {
            if (isStopped()) run.session.controller.cancel()
            RuntimeInvocationScope.withControllerSuspend(run.session.controller) {
                publish(run, execute(run))
            }
        }
    }

    private suspend fun publish(run: R, outcome: RuntimeExecutionOutcome<*>) {
        if (outcome.suspendedForApproval) {
            approvals.publish(
                context, run.approvalSnapshot(), outcome.result.pause?.pendingCallId,
                run.session.approvalReply, isStopped = isStopped, dispatch = dispatchDecision,
            )
            mainHandler.post { if (!isStopped()) onSuspended(run) }
        } else if (outcome.shouldUpdateHost) {
            val completed = outcome.response?.let { response ->
                outcome.completedRequest?.let { CompletedRunContext(it, response) }
            }
            onTerminal(run, outcome.result, completed)
        }
    }

    fun stop(liveRuns: List<R>) {
        liveRuns.forEach { run ->
            run.session.controller.cancel()
            failBeforeExecution(run, "Agent Runtime 服务已停止")
        }
    }

    fun cancel(runId: String, onStopping: (R) -> Unit) {
        if (runId.isBlank()) return
        val run = runs.get(runId) ?: return
        if (run.preparing) {
            run.session.controller.cancel()
            failBeforeExecution(run, "已停止")
        } else if (!run.session.isTerminal) {
            run.session.controller.cancel()
            onStopping(run)
        }
    }
}

/** Only for the private approval store. Archives and client replies must use snapshotRequest. */
fun RuntimeRunHandle<AgentRuntimeSession>.approvalSnapshot(): AgentRuntimeWire.RunRequest {
    val prepared = request
    val snapshot = snapshotRequest(prepared)
    return if (prepared.operation == AgentRuntimeWire.OP_DIRECT_MEDIA) {
        snapshot.copy(directMediaArguments = prepared.directMediaArguments)
    } else snapshot
}

data class RuntimeExecutionOutcome<out Guard>(
    val result: AgentRuntimeWire.RunResult,
    val entrySurfaceGuard: Guard?,
    val completedRequest: AgentRuntimeWire.RunRequest? = null,
    val response: io.github.mangi.nexo.agent.model.AgentModelResponse.Text? = null,
    val shouldUpdateHost: Boolean,
    val suspendedForApproval: Boolean = false,
)

data class CompletedRunContext(
    val request: AgentRuntimeWire.RunRequest,
    val response: io.github.mangi.nexo.agent.model.AgentModelResponse.Text,
)
