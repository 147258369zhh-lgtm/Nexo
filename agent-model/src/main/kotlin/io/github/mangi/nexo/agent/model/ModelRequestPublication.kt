package io.github.mangi.nexo.agent.model

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/** Tracks the tool schemas actually sent to a provider during one model run. */
class ModelRequestPublication(
    initialRound: Int,
    private val trace: (Int, Set<String>) -> Unit,
) {
    private val names = AtomicReference<Set<String>>(emptySet())
    private val round = AtomicInteger(initialRound)

    fun beginRound(value: Int) { round.set(value) }
    fun wasPublished(name: String): Boolean = name in names.get()

    /** Recheck live restrictions even if the provider keeps an older signed schema prefix. */
    fun guardedExecutor(
        executor: AgentToolProtocol.ToolExecutor,
        boundaryDenial: (String) -> JSONObject?,
        capabilityDenial: (String) -> JSONObject?,
        discoveryDenial: ((String) -> JSONObject?)?,
        discovery: ((String, JSONObject) -> JSONObject?)?,
    ): AgentToolProtocol.ToolExecutor = AgentToolProtocol.ToolExecutor { call ->
        if (!wasPublished(call.name)) {
            val receipt = JSONObject().put("ok", false).put("code", "TOOL_NOT_AVAILABLE")
                .put("message", "本轮请求未提供该工具，请在下一轮核对可用工具")
            return@ToolExecutor AgentToolProtocol.ToolResult(receipt.toString())
        }
        val denial = boundaryDenial(call.name) ?: capabilityDenial(call.name) ?: discoveryDenial?.invoke(call.name)
        if (denial != null) return@ToolExecutor AgentToolProtocol.ToolResult(denial.toString())
        val result = discovery?.invoke(call.name, JSONObject(call.argumentsJson.ifBlank { "{}" }))
        if (result != null) return@ToolExecutor AgentToolProtocol.ToolResult(result.toString())
        executor.execute(call)
    }

    inline fun publish(
        projected: ProviderRequest,
        noinline onEvent: (ProviderEvent) -> Unit,
        confirmUsage: (ProviderRequest) -> Unit,
        send: (ProviderRequest, (ProviderEvent) -> Unit) -> ProviderResponse,
    ): ProviderResponse {
        val recordPublished = recorder(projected)
        val response = send(projected) { event ->
            onEvent(event)
            if (event == ProviderEvent.RequestStarted) recordPublished()
        }
        recordPublished()
        confirmUsage(projected)
        return response
    }

    /** A single logical provider request may report the start more than once during retry. */
    fun recorder(request: ProviderRequest): () -> Unit {
        if (!request.purpose.allowsTools) return {}
        val published = request.effectiveTools.toolNames()
        val currentRound = round.get()
        val recorded = AtomicBoolean()
        return {
            if (recorded.compareAndSet(false, true)) {
                names.set(published)
                trace(currentRound, published)
            }
        }
    }
}
