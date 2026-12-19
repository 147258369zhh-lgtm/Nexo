package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.PluginInvocationPath
import org.json.JSONObject

data class MiniAppToolApprovalRequest(
    val id: String,
    val requesterId: String,
    val providerId: String,
    val toolName: String,
    val providerVersion: String,
    val contractVersion: Int,
    val schemaDigest: String,
    val argumentsDigest: String,
)

/** The app owns runtime approval, page access, capability policy and watcher eligibility. */
interface Plugin2InvocationHost {
    val store: Plugin2ToolRegistry
    fun listOperational(): List<Plugin2Record>
    fun appendLog(pluginId: String, level: String, message: String)

    suspend fun invokeHandler(
        pluginId: String,
        handler: String,
        args: JSONObject,
        expectedRecord: Plugin2Record? = null,
        invocationPath: PluginInvocationPath,
    ): JSONObject

    suspend fun invokePage(
        pluginId: String,
        method: String,
        params: JSONObject,
        expectedRecord: Plugin2Record?,
        approveToolCall: (suspend (MiniAppToolApprovalRequest) -> Boolean)?,
        onStreamChunk: ((String) -> Unit)?,
    ): JSONObject

    suspend fun dispatchBroker(
        pluginId: String,
        method: String,
        params: JSONObject,
        expectedRecord: Plugin2Record? = null,
        approveToolCall: (suspend (MiniAppToolApprovalRequest) -> Boolean)?,
    ): JSONObject

    suspend fun dispatchEventWatchers(event: String, payload: JSONObject, recipientPluginId: String?)
}
