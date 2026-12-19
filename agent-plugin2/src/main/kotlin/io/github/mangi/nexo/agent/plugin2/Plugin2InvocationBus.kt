package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.PluginInvocationPath
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

data class Plugin2InvocationTraceEntry(
    val seq: Long,
    val timestampMs: Long,
    val path: PluginInvocationPath,
    val origin: PolicyOrigin,
    val pluginId: String,
    val target: String,
    val ok: Boolean,
    val durationMs: Long,
    val errorCode: String? = null,
)

/**
 * Unified 5-path invocation bus for Nexo Plugin 2.0:
 * 1. [PluginInvocationPath.UI_DIRECT] — 0-token direct call from native Miuix slots / QuickLaunch (`LOCAL_USER`)
 * 2. [PluginInvocationPath.AGENT_TOOL_OR_CLI] — Agent lazy `HostKind.PLUGIN` tool or `nexo plugin invoke`
 * 3. [PluginInvocationPath.PLUGIN_UI_BRIDGE] — WebView UI -> `MiniAppCapabilityBroker` -> [Plugin2RuntimeFenceEnforcer] + PolicyEngine
 * 4. [PluginInvocationPath.PLUGIN_TO_PLUGIN_EXPORT] — Contract-checked `tools.invoke` across QuickJS & Ubuntu
 * 5. [PluginInvocationPath.SYSTEM_EVENT_OR_SCHEDULE] — 0-token deterministic [Plugin2EventDispatcher] (`AUTOMATION_TASK`)
 */
class Plugin2InvocationBus(
    private val host: Plugin2InvocationHost,
) {
    private var nextSequence = 1L
    private val traceRing = ArrayDeque<Plugin2InvocationTraceEntry>(MAX_TRACES)
    private val _traces = MutableStateFlow<List<Plugin2InvocationTraceEntry>>(emptyList())
    val traces: StateFlow<List<Plugin2InvocationTraceEntry>> = _traces.asStateFlow()
    val eventDispatcher = Plugin2EventDispatcher(host)

    /** Path #1: Native Miuix slot / composer bar / message footer 0-token direct invocation. */
    suspend fun invokeUiDirect(
        pluginId: String,
        handler: String,
        args: JSONObject = JSONObject(),
    ): JSONObject = traced(
        path = PluginInvocationPath.UI_DIRECT,
        origin = PolicyOrigin.LOCAL_USER,
        pluginId = pluginId,
        target = handler,
    ) {
        host.invokeHandler(
            pluginId = pluginId,
            handler = handler,
            args = args,
            invocationPath = PluginInvocationPath.UI_DIRECT,
        )
    }

    /** Path #2: Agent lazy tool call or `nexo plugin invoke` CLI bridge invocation. */
    suspend fun invokeAgentOrCli(
        pluginId: String,
        handlerOrTool: String,
        args: JSONObject = JSONObject(),
        origin: PolicyOrigin = PolicyOrigin.LOCAL_USER,
    ): JSONObject = traced(
        path = PluginInvocationPath.AGENT_TOOL_OR_CLI,
        origin = origin,
        pluginId = pluginId,
        target = handlerOrTool,
    ) {
        val record = host.store.findRecord(pluginId)
            ?: throw Plugin2InvocationDenied("插件未安装：$pluginId", "PLUGIN2_NOT_INSTALLED")
        val resolvedHandler = Plugin2ToolCatalog.resolveHandler(record, handlerOrTool)
        host.invokeHandler(
            pluginId = record.id,
            handler = resolvedHandler,
            args = args,
            expectedRecord = record,
            invocationPath = PluginInvocationPath.AGENT_TOOL_OR_CLI,
        )
    }

    /** Path #3: Plugin WebView UI -> Host Capability Bus (`MiniAppCapabilityBroker` + `PolicyEngine`). */
    suspend fun invokePluginUiBridge(
        pluginId: String,
        method: String,
        params: JSONObject = JSONObject(),
        expectedRecord: Plugin2Record? = null,
        approveToolCall: (suspend (MiniAppToolApprovalRequest) -> Boolean)? = null,
        onStreamChunk: ((String) -> Unit)? = null,
    ): JSONObject = traced(
        path = PluginInvocationPath.PLUGIN_UI_BRIDGE,
        origin = PolicyOrigin.PLUGIN_RUNTIME,
        pluginId = pluginId,
        target = method,
    ) {
        host.invokePage(
            pluginId = pluginId,
            method = method,
            params = params,
            expectedRecord = expectedRecord,
            approveToolCall = approveToolCall,
            onStreamChunk = onStreamChunk,
        )
    }

    /** Path #4: Contract-checked plugin-to-plugin `export` invocation across QuickJS & Ubuntu runtimes. */
    suspend fun invokePluginExport(
        requesterId: String,
        targetQualifiedName: String,
        providerId: String,
        providerVersion: String,
        contractVersion: Int,
        args: JSONObject = JSONObject(),
        approveToolCall: (suspend (MiniAppToolApprovalRequest) -> Boolean)? = null,
    ): JSONObject = traced(
        path = PluginInvocationPath.PLUGIN_TO_PLUGIN_EXPORT,
        origin = PolicyOrigin.PLUGIN_RUNTIME,
        pluginId = requesterId,
        target = targetQualifiedName,
    ) {
        val params = JSONObject()
            .put("name", targetQualifiedName)
            .put("providerId", providerId)
            .put("providerVersion", providerVersion)
            .put("contractVersion", contractVersion)
            .put("args", args)
        host.dispatchBroker(
            pluginId = requesterId,
            method = "tools.invoke",
            params = params,
            approveToolCall = approveToolCall,
        )
    }

    /** Path #5A: Broadcast deterministic system/lifecycle event (0 LLM tokens). */
    suspend fun invokeSystemEvent(
        event: String,
        payload: JSONObject = JSONObject(),
        recipientPluginId: String? = null,
    ): List<Plugin2EventDispatchOutcome> {
        val started = System.currentTimeMillis()
        val outcomes = eventDispatcher.dispatchEvent(event, payload, recipientPluginId)
        val ok = outcomes.all { it.ok }
        recordTrace(
            path = PluginInvocationPath.SYSTEM_EVENT_OR_SCHEDULE,
            origin = PolicyOrigin.AUTOMATION_TASK,
            pluginId = recipientPluginId ?: "*",
            target = event,
            ok = ok,
            durationMs = (System.currentTimeMillis() - started).coerceAtLeast(0L),
            errorCode = outcomes.firstOrNull { !it.ok }?.error,
        )
        return outcomes
    }

    /** Path #5B: Scheduled task deterministic plugin action (0 LLM tokens). */
    suspend fun invokeScheduledAction(
        pluginId: String,
        handlerOrTool: String,
        args: JSONObject = JSONObject(),
        taskRunId: String = "",
    ): JSONObject = traced(
        path = PluginInvocationPath.SYSTEM_EVENT_OR_SCHEDULE,
        origin = PolicyOrigin.AUTOMATION_TASK,
        pluginId = pluginId,
        target = handlerOrTool,
    ) {
        eventDispatcher.dispatchScheduledAction(pluginId, handlerOrTool, args, taskRunId)
    }

    /** Reverse host bridge `bus.call` routing strictly through `MiniAppCapabilityBroker` + PolicyEngine. */
    suspend fun handleBusCall(
        requester: Plugin2Record,
        params: JSONObject,
        approveToolCall: (suspend (MiniAppToolApprovalRequest) -> Boolean)? = null,
    ): JSONObject = traced(
        path = PluginInvocationPath.PLUGIN_UI_BRIDGE,
        origin = PolicyOrigin.PLUGIN_RUNTIME,
        pluginId = requester.id,
        target = "bus.call:${params.optString("target").ifBlank { params.optString("tool") }}",
    ) {
        host.dispatchBroker(
            pluginId = requester.id,
            method = "bus.call",
            params = params,
            expectedRecord = requester,
            approveToolCall = approveToolCall,
        )
    }

    private suspend fun traced(
        path: PluginInvocationPath,
        origin: PolicyOrigin,
        pluginId: String,
        target: String,
        block: suspend () -> JSONObject,
    ): JSONObject {
        val started = System.currentTimeMillis()
        return try {
            val out = block()
            recordTrace(path, origin, pluginId, target, true, (System.currentTimeMillis() - started).coerceAtLeast(0L))
            out
        } catch (t: Throwable) {
            val code = (t as? Plugin2InvocationDenied)?.code ?: t.javaClass.simpleName
            recordTrace(path, origin, pluginId, target, false, (System.currentTimeMillis() - started).coerceAtLeast(0L), code)
            throw t
        }
    }

    private fun recordTrace(
        path: PluginInvocationPath,
        origin: PolicyOrigin,
        pluginId: String,
        target: String,
        ok: Boolean,
        durationMs: Long,
        errorCode: String? = null,
    ) {
        synchronized(traceRing) {
            val entry = Plugin2InvocationTraceEntry(
                seq = nextSequence++,
                timestampMs = System.currentTimeMillis(),
                path = path,
                origin = origin,
                pluginId = pluginId,
                target = target,
                ok = ok,
                durationMs = durationMs,
                errorCode = errorCode,
            )
            if (traceRing.size >= MAX_TRACES) traceRing.removeFirst()
            traceRing.addLast(entry)
            _traces.value = traceRing.toList()
        }
    }

    private companion object {
        const val MAX_TRACES = 128
    }
}
