package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.PluginInvocationPath
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/**
 * Invocation Path #5 (`SYSTEM_EVENT_OR_SCHEDULE`): deterministic, 0-token dispatcher for
 * `Plugin2HookEvents` (including `schedule.fired` & `system.event`), manifest `triggers`,
 * and scheduled task `pluginAction` execution under `PolicyOrigin.AUTOMATION_TASK`.
 *
 * Supports BOTH QuickJS and Ubuntu Python/Node plugins cleanly.
 */
class Plugin2EventDispatcher internal constructor(
    private val host: Plugin2InvocationHost,
) {

    suspend fun dispatchEvent(
        event: String,
        payload: JSONObject = JSONObject(),
        recipientPluginId: String? = null,
    ): List<Plugin2EventDispatchOutcome> {
        checkActive()
        if (RunExecutionScope.current()?.isOnDeviceOnly == true || host.store.isSafeMode()) {
            return emptyList()
        }
        val candidates = if (!recipientPluginId.isNullOrBlank()) {
            listOfNotNull(host.store.findRecord(recipientPluginId)?.takeIf { it.isOperational(false) })
        } else {
            host.listOperational()
        }
        val outcomes = mutableListOf<Plugin2EventDispatchOutcome>()
        for (record in candidates) {
            if (record.manifest.runtime == null) continue
            val matchedHandlers = Plugin2Events.handlers(record.manifest, event)
            for (handler in matchedHandlers) {
                checkActive()
                if (RunExecutionScope.current()?.isOnDeviceOnly == true) return outcomes
                val outcome = Plugin2Events.invoke(record, handler, event, payload) { args ->
                    host.invokeHandler(
                        pluginId = record.id,
                        handler = handler,
                        args = args,
                        expectedRecord = record,
                        invocationPath = PluginInvocationPath.SYSTEM_EVENT_OR_SCHEDULE,
                    )
                }
                if (!outcome.ok) {
                    host.appendLog(record.id, "WARN", "event $event [$handler] failed: ${outcome.error}")
                }
                outcomes += outcome
            }
        }
        checkActive()
        if (RunExecutionScope.current()?.isOnDeviceOnly == true) return outcomes
        try {
            host.dispatchEventWatchers(event, payload, recipientPluginId)
        } catch (failure: Exception) {
            checkActive()
            val code = Plugin2Events.failureCode(failure)
            host.appendLog(recipientPluginId ?: "*", "WARN", "Watcher dispatch failed: $code")
        }
        checkActive()
        return outcomes
    }

    suspend fun dispatchScheduledAction(
        pluginId: String,
        handlerOrTool: String,
        args: JSONObject = JSONObject(),
        taskRunId: String = "",
    ): JSONObject {
        checkActive()
        val record = requirePlugin2InvocationRecord(
            current = host.store.findRecord(pluginId),
            expected = null,
            safeMode = host.store.isSafeMode(),
        )
        val resolvedHandler = Plugin2ToolCatalog.resolveHandler(record, handlerOrTool)
        require(resolvedHandler.isNotBlank()) { "定时任务未指定插件处理器" }
        val payload = JSONObject(args.toString()).apply {
            if (taskRunId.isNotBlank()) put("_taskRunId", taskRunId)
            put("_event", Plugin2HookEvents.SCHEDULE_FIRED)
            put("_invocationPath", PluginInvocationPath.SYSTEM_EVENT_OR_SCHEDULE.wireValue)
        }
        return host.invokeHandler(
            pluginId = record.id,
            handler = resolvedHandler,
            args = payload,
            expectedRecord = record,
            invocationPath = PluginInvocationPath.SYSTEM_EVENT_OR_SCHEDULE,
        )
    }

    suspend fun dispatchObserveHook(event: String, payload: JSONObject) {
        require(event != Plugin2HookEvents.AGENT_TOOL_BEFORE && event != Plugin2HookEvents.AGENT_TOOL_AFTER)
        dispatchEvent(event, payload)
    }

    suspend fun dispatchToolAfter(target: Plugin2ToolEntry, result: JSONObject) {
        val payload = JSONObject().put("tool", target.qualifiedName).put("result", result)
        dispatchEvent(Plugin2HookEvents.AGENT_TOOL_AFTER, payload, recipientPluginId = target.plugin.id)
    }

    suspend fun dispatchToolBefore(target: Plugin2ToolEntry, arguments: JSONObject): JSONObject {
        val event = Plugin2HookEvents.AGENT_TOOL_BEFORE
        val initialPayload = JSONObject().put("tool", target.qualifiedName).put("arguments", arguments)
        checkActive()
        if (RunExecutionScope.current()?.isOnDeviceOnly == true || host.store.isSafeMode()) return initialPayload
        val record = target.plugin
        val hooks = record.manifest.contributes.hooks.filter { it.event == event && it.mode == "transform" }
        if (hooks.isEmpty()) return initialPayload
        val current = JSONObject(initialPayload.toString())
        hooks.forEach { hook ->
            checkActive()
            if (RunExecutionScope.current()?.isOnDeviceOnly == true) return initialPayload
            try {
                val out = host.invokeHandler(
                    record.id, hook.handler, current,
                    expectedRecord = record,
                    invocationPath = PluginInvocationPath.AGENT_TOOL_OR_CLI,
                )
                checkActive()
                if (RunExecutionScope.current()?.isOnDeviceOnly == true) return initialPayload
                if (out.optBoolean("cancel", false)) {
                    current.put("_cancelled", true)
                    current.put("_reason", out.optString("reason", "被插件 ${record.id} 拦截"))
                    return current
                }
                out.optJSONObject("patch")?.let { patch ->
                    val keys = patch.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        current.put(k, patch.get(k))
                    }
                }
            } catch (failure: Exception) {
                checkActive()
                val code = Plugin2Events.failureCode(failure)
                host.appendLog(record.id, "ERROR", "transform hook $event failed: $code")
            }
        }
        return if (RunExecutionScope.current()?.isOnDeviceOnly == true) initialPayload else current
    }

    private suspend fun checkActive() {
        currentCoroutineContext().ensureActive()
        RunExecutionScope.current()?.throwIfStopped()
    }
}
