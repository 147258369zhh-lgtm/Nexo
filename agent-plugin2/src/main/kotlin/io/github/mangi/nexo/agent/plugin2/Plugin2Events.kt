package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.PluginInvocationPath
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

data class Plugin2EventDispatchOutcome(
    val pluginId: String,
    val handler: String,
    val event: String,
    val ok: Boolean,
    val result: JSONObject? = null,
    val error: String? = null,
)

object Plugin2Events {
    fun handlers(manifest: Plugin2Manifest, event: String): List<String> = buildList {
        manifest.contributes.hooks
            .filter { it.event == event && it.mode == "observe" }
            .forEach { add(it.handler) }
        manifest.triggers.filter { it.event == event }.forEach { add(it.handler) }
    }.distinct()

    suspend fun invoke(
        record: Plugin2Record,
        handler: String,
        event: String,
        payload: JSONObject,
        invokeHandler: suspend (JSONObject) -> JSONObject,
    ): Plugin2EventDispatchOutcome {
        currentCoroutineContext().ensureActive()
        val args = JSONObject(payload.toString())
            .put("_event", event)
            .put("_invocationPath", PluginInvocationPath.SYSTEM_EVENT_OR_SCHEDULE.wireValue)
        return try {
            val result = invokeHandler(args)
            currentCoroutineContext().ensureActive()
            Plugin2EventDispatchOutcome(record.id, handler, event, ok = true, result = result)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            Plugin2EventDispatchOutcome(record.id, handler, event, ok = false, error = failureCode(failure))
        }
    }

    /** Keep host stop signals out of ordinary failure receipts and plugin payloads out of traces. */
    fun failureCode(failure: Exception): String {
        if (failure is CancellationException || failure is RunStopSignal || failure is RunSuspendedForApprovalException) {
            throw failure
        }
        return (failure as? Plugin2InvocationDenied)?.code ?: failure.javaClass.simpleName
    }
}
