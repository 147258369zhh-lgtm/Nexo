package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.PluginInvocationPath
import org.json.JSONObject

internal class AppPluginInvocationHost(private val runtime: Plugin2RuntimeManager) : Plugin2InvocationHost {
    override val store: Plugin2ToolRegistry get() = runtime.store

    override fun listOperational() = runtime.store.listOperational()

    override fun appendLog(pluginId: String, level: String, message: String) =
        runtime.appendLog(pluginId, level, message)

    override suspend fun invokeHandler(
        pluginId: String,
        handler: String,
        args: JSONObject,
        expectedRecord: Plugin2Record?,
        invocationPath: PluginInvocationPath,
    ) = runtime.invokeHandler(pluginId, handler, args, expectedRecord, invocationPath = invocationPath)

    override suspend fun invokePage(
        pluginId: String,
        method: String,
        params: JSONObject,
        expectedRecord: Plugin2Record?,
        approveToolCall: (suspend (MiniAppToolApprovalRequest) -> Boolean)?,
        onStreamChunk: ((String) -> Unit)?,
    ) = runtime.invokeHostBridge(
        pluginId, method, params, expectedRecord,
        fromPage = true,
        approveToolCall = approveToolCall,
        onStreamChunk = onStreamChunk,
    )

    override suspend fun dispatchBroker(
        pluginId: String,
        method: String,
        params: JSONObject,
        expectedRecord: Plugin2Record?,
        approveToolCall: (suspend (MiniAppToolApprovalRequest) -> Boolean)?,
    ) = runtime.capabilityBroker.dispatch(pluginId, method, params, expectedRecord, approveToolCall)

    override suspend fun dispatchEventWatchers(event: String, payload: JSONObject, recipientPluginId: String?) {
        runtime.watcherEngine.dispatchEventWatchers(event, payload, recipientPluginId)
    }
}
