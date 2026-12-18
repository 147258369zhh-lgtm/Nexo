package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.capability.NexoRunHosts
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.deferredForSteering
import io.github.mangi.nexo.agent.plugin2.Plugin2CallUnconfirmed
import io.github.mangi.nexo.agent.plugin2.Plugin2InvocationDenied
import io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager
import io.github.mangi.nexo.agent.plugin2.Plugin2ToolEntry
import io.github.zhh_lgtm.nexo.kernel.api.PluginInvocationPath
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * Executes a MiniApp / Plugin2 tool call through before/after hooks with steering,
 * cancellation, and approval-suspension propagation.
 */
internal object RunPlugin2ToolBridge {

    suspend fun execute(
        plugin2Runtime: Plugin2RuntimeManager,
        plugin2Entry: Plugin2ToolEntry,
        call: AgentToolProtocol.ToolCall,
        runController: AgentRunController,
        runHosts: NexoRunHosts,
        authorizeToolCall: suspend (AgentToolProtocol.ToolCall, AgentRunController) -> AgentToolProtocol.ToolResult?,
        onDispatch: (AgentToolProtocol.ToolCall, String) -> Unit,
    ): AgentToolProtocol.ToolResult = RuntimeInvocationScope.withControllerSuspend(runController) {
        val rawArgs = runCatching { JSONObject(call.argumentsJson) }.getOrElse { JSONObject() }
        val before = plugin2Runtime.dispatchToolBefore(plugin2Entry, rawArgs)
        if (before.optBoolean("_cancelled", false)) {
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
                authorizeToolCall(finalCall, runController)?.let { return@withControllerSuspend it }
            }
            runController.throwIfCancelled()
            if (runController.instructionsPending) {
                return@withControllerSuspend deferredForSteering(finalCall)
            }
            onDispatch(finalCall, runHosts.hostId(finalCall.name)?.value ?: "plugin2")
            val out = runCatching {
                plugin2Runtime.invokeHandler(
                    pluginId = plugin2Entry.plugin.id,
                    handler = plugin2Entry.tool.handler,
                    args = effectiveArgs,
                    expectedRecord = plugin2Entry.plugin,
                    invocationPath = PluginInvocationPath.AGENT_TOOL_OR_CLI,
                )
            }.getOrElse { err ->
                if (err is RunSuspendedForApprovalException ||
                    err is AgentRunPauseException ||
                    err is AgentRunCancelledException ||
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
            plugin2Runtime.dispatchToolAfter(plugin2Entry, out)
            AgentToolProtocol.ToolResult(out.toString())
        }
    }
}
