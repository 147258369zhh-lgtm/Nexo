package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.deferredForSteering
import io.github.mangi.nexo.agent.plugin2.Plugin2CallUnconfirmed
import io.github.mangi.nexo.agent.plugin2.Plugin2InvocationDenied
import io.github.mangi.nexo.agent.plugin2.Plugin2Runtime
import io.github.mangi.nexo.agent.plugin2.Plugin2ToolEntry
import io.github.zhh_lgtm.nexo.kernel.api.PluginInvocationPath
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * Executes a MiniApp / Plugin2 tool call through before/after hooks with steering,
 * cancellation, and approval-suspension propagation.
 */
suspend fun Plugin2Runtime.executeRunTool(
    plugin2Entry: Plugin2ToolEntry,
    call: AgentToolProtocol.ToolCall,
    authorizeToolCall: suspend (AgentToolProtocol.ToolCall) -> AgentToolProtocol.ToolResult?,
    throwIfCancelled: () -> Unit,
    instructionsPending: () -> Boolean,
    onDispatch: (AgentToolProtocol.ToolCall) -> Unit,
): AgentToolProtocol.ToolResult {
    val rawArgs = runCatching { JSONObject(call.argumentsJson) }.getOrElse { JSONObject() }
    val before = dispatchToolBefore(plugin2Entry, rawArgs)
    return if (before.optBoolean("_cancelled", false)) {
        AgentToolProtocol.ToolResult(
            JSONObject()
                .put("ok", false)
                .put("code", "PLUGIN2_HOOK_CANCELLED")
                .put("message", before.optString("_reason", "被插件拦截"))
                .toString(),
        )
    } else {
        val effectiveArgs = before.optJSONObject("arguments") ?: rawArgs
        val finalCall = plugin2EffectiveCall(call, effectiveArgs)
        if (finalCall !== call) {
            authorizeToolCall(finalCall)?.let { return it }
        }
        throwIfCancelled()
        if (instructionsPending()) {
            return deferredForSteering(finalCall)
        }
        onDispatch(finalCall)
        val out = runCatching {
            invokeHandler(
                pluginId = plugin2Entry.plugin.id,
                handler = plugin2Entry.tool.handler,
                args = effectiveArgs,
                expectedRecord = plugin2Entry.plugin,
                invocationPath = PluginInvocationPath.AGENT_TOOL_OR_CLI,
            )
        }.getOrElse { err ->
            if (err is RunSuspendedForApprovalException ||
                err is RunStopSignal ||
                err is CancellationException
            ) {
                throw err
            }
            JSONObject().put("ok", false).put("error", err.message ?: "PLUGIN2_TOOL_ERROR").apply {
                if (err is Plugin2CallUnconfirmed) {
                    put("code", "ACTION_OUTCOME_UNKNOWN")
                    put("outcome_unknown", true)
                } else if (err is Plugin2InvocationDenied) {
                    put("code", err.code)
                }
            }
        }
        dispatchToolAfter(plugin2Entry, out)
        AgentToolProtocol.ToolResult(out.toString())
    }
}

internal fun plugin2EffectiveCall(call: AgentToolProtocol.ToolCall, arguments: JSONObject): AgentToolProtocol.ToolCall {
    val json = arguments.toString()
    if (call.argumentsJson == json) return call
    val digest = A2AToolCallIdentity.canonicalArgumentsDigest(arguments)
    if (digest.isNotEmpty() && digest == A2AToolCallIdentity.canonicalArgumentsDigest(call.argumentsJson)) return call
    return call.copy(argumentsJson = json)
}
