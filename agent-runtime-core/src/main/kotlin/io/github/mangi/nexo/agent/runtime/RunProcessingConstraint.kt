package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.nexo.agent.model.LongMessagePromptOptimization
import org.json.JSONArray

object RunProcessingConstraint {
    fun fromUserText(text: String): Boolean = LongMessagePromptOptimization.requiresLocalProcessing(text)

    fun fromRequest(request: AgentRuntimeWire.RunRequest): Boolean {
        if (request.onDeviceOnly) return true
        val handoff = request.handoff?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE } ?: return false
        val payload = AgentUiHandoffPayload.from(handoff.payload)
        if (payload.onDeviceOnly == true) return true
        if (request.operation != AgentRuntimeWire.OP_CHAT) return false
        if (payload.promptSupplement?.let { fromUserText(it.text) } == true ||
            payload.supplements.any { fromUserText(it.text) }) return true
        return payload.onDeviceOnly == null && fromUserText(AgentFileReferencePromptCodec.parse(request.prompt).request)
    }

    fun fromAnswer(answer: String, freeText: Boolean, options: List<String>, forms: JSONArray?): Boolean {
        if (forms == null) return freeText && answer !in options && fromUserText(answer)
        return (0 until forms.length()).any { index ->
            val row = forms.getJSONObject(index)
            fromUserText(row.optString("text")) || fromUserText(row.optString("other_text"))
        }
    }
}
