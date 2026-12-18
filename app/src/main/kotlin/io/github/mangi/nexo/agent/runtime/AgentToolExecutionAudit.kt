package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import org.json.JSONObject

internal class AgentToolExecutionAudit(private val store: ApprovalLearningStore) {
    suspend fun executeSuspend(
        runId: String,
        controller: AgentRunController,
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
            return RuntimeInvocationScope.withDeviceExecutionTraceSuspend(deviceTrace) {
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
            runCatching { record(if (handlerHost == null) "not_dispatched" else "uncertain_or_failed") }
            throw failure
        }
    }

    fun execute(
        runId: String,
        controller: AgentRunController,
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
            return RuntimeInvocationScope.withDeviceExecutionTrace(deviceTrace) {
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
            runCatching { record(if (handlerHost == null) "not_dispatched" else "uncertain_or_failed") }
            throw failure
        }
    }

    fun rejected(runId: String, controller: AgentRunController, call: AgentToolProtocol.ToolCall) {
        store.executionResult(runId, call.name, digest(call), "not_dispatched", call.id,
            sourcePluginIds = controller.sourcePluginIds)
    }

    private fun digest(call: AgentToolProtocol.ToolCall): String =
        A2AToolCallIdentity.canonicalArgumentsDigest(call.argumentsJson)
}
