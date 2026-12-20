package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.run.DeviceExecutionTrace
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import org.json.JSONObject

class AgentToolExecutionAudit(
    private val store: ApprovalLearningStore,
    private val withTrace: (DeviceExecutionTrace, () -> AgentToolProtocol.ToolResult) -> AgentToolProtocol.ToolResult,
    private val withTraceSuspend: suspend (DeviceExecutionTrace, suspend () -> AgentToolProtocol.ToolResult) -> AgentToolProtocol.ToolResult,
) {
    suspend fun executeSuspend(
        runId: String,
        controller: RunLifecycle,
        call: AgentToolProtocol.ToolCall,
        onSettled: (AgentToolProtocol.ToolCall) -> Unit = {},
        dispatch: suspend ((AgentToolProtocol.ToolCall, String) -> Unit) -> AgentToolProtocol.ToolResult,
    ): AgentToolProtocol.ToolResult {
        var dispatchedCall = call
        var handlerHost: String? = null
        val deviceTrace = DeviceExecutionTrace()
        fun record(outcome: String) {
            onSettled(call)
            if (dispatchedCall !== call) onSettled(dispatchedCall)
            store.executionResult(
                runId, dispatchedCall.name, digest(dispatchedCall), outcome, call.id,
                handlerHost, controller.sourcePluginIds, deviceTrace.snapshot(),
            )
        }
        try {
            return withTraceSuspend(deviceTrace) {
                dispatch { dispatched, host ->
                    dispatchedCall = dispatched
                    handlerHost = host
                }
            }.also { result ->
                val payload = runCatching { JSONObject(result.content) }.getOrNull()
                record(
                    when {
                        handlerHost == null -> "not_dispatched"
                        payload?.optString("code") == "ACTION_OUTCOME_UNKNOWN" ||
                            payload?.optBoolean("outcome_unknown") == true -> "outcome_unknown"
                        payload?.optBoolean("ok", true) == false -> "tool_reported_failure"
                        else -> "returned"
                    },
                )
            }
        } catch (suspended: RunSuspendedForApprovalException) {
            throw suspended
        } catch (pause: AgentRunPauseException) {
            throw pause
        } catch (failure: Throwable) {
            try {
                record(if (handlerHost == null) "not_dispatched" else "uncertain_or_failed")
            } catch (audit: Exception) {
                if (audit is kotlinx.coroutines.CancellationException || audit is InterruptedException ||
                    audit is io.github.zhh_lgtm.nexo.run.RunStopSignal) {
                    if (audit !== failure) audit.addSuppressed(failure)
                    throw audit
                }
                if (audit !== failure) failure.addSuppressed(audit)
            }
            throw failure
        }
    }

    fun execute(
        runId: String,
        controller: RunLifecycle,
        call: AgentToolProtocol.ToolCall,
        onSettled: (AgentToolProtocol.ToolCall) -> Unit = {},
        dispatch: ((AgentToolProtocol.ToolCall, String) -> Unit) -> AgentToolProtocol.ToolResult,
    ): AgentToolProtocol.ToolResult {
        var dispatchedCall = call
        var handlerHost: String? = null
        val deviceTrace = DeviceExecutionTrace()
        fun record(outcome: String) {
            onSettled(call)
            if (dispatchedCall !== call) onSettled(dispatchedCall)
            store.executionResult(runId, dispatchedCall.name, digest(dispatchedCall), outcome, call.id,
                handlerHost, controller.sourcePluginIds, deviceTrace.snapshot())
        }
        try {
            return withTrace(deviceTrace) {
                dispatch { dispatched, host ->
                    dispatchedCall = dispatched
                    handlerHost = host
                }
            }.also { result ->
                val payload = runCatching { JSONObject(result.content) }.getOrNull()
                record(when {
                    handlerHost == null -> "not_dispatched"
                    payload?.optString("code") == "ACTION_OUTCOME_UNKNOWN" ||
                        payload?.optBoolean("outcome_unknown") == true -> "outcome_unknown"
                    payload?.optBoolean("ok", true) == false -> "tool_reported_failure"
                    else -> "returned"
                })
            }
        } catch (suspended: RunSuspendedForApprovalException) {
            throw suspended
        } catch (pause: AgentRunPauseException) {
            throw pause
        } catch (failure: Throwable) {
            try {
                record(if (handlerHost == null) "not_dispatched" else "uncertain_or_failed")
            } catch (audit: Exception) {
                if (audit is kotlinx.coroutines.CancellationException || audit is InterruptedException ||
                    audit is io.github.zhh_lgtm.nexo.run.RunStopSignal) {
                    if (audit !== failure) audit.addSuppressed(failure)
                    throw audit
                }
                if (audit !== failure) failure.addSuppressed(audit)
            }
            throw failure
        }
    }

    fun rejected(runId: String, controller: RunLifecycle, call: AgentToolProtocol.ToolCall) {
        store.executionResult(runId, call.name, digest(call), "not_dispatched", call.id,
            sourcePluginIds = controller.sourcePluginIds)
    }

    private fun digest(call: AgentToolProtocol.ToolCall): String =
        A2AToolCallIdentity.canonicalArgumentsDigest(call.argumentsJson)
}
