package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.prompt.PromptAssembler
import io.github.mangi.nexo.agent.prompt.PromptRuntimeHooks
import io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderTypes
import org.json.JSONArray
import org.json.JSONObject

object ModelRequestProjector {

    /** The live status belongs to the outgoing turn only, never to persisted user history. */
    fun withDynamicTail(request: ProviderRequest, tail: String?): ProviderRequest {
        if (tail.isNullOrBlank() || request.purpose != ProviderRequestPurpose.CHAT) return request
        return request.copy(messages = JSONArray(request.messages.toString()).put(
            JSONObject().put("role", "user").put("content", tail)
                .put(io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER, true),
        ))
    }

    /** Apply the actual per-request schema after policy, workflow and extension filtering. */
    fun forRequest(
        request: ProviderRequest,
        promptInjection: ResolvedPromptInjection = ResolvedPromptInjection(),
        compactionThresholdPercent: Int = 70,
    ): ProviderRequest {
        val config = request.effectiveConfig
        val local = config.isEmbeddedLocalTextModel()
        val tools = request.effectiveTools
        val available = (0 until tools.length()).mapNotNullTo(hashSetOf()) { index ->
            tools.optJSONObject(index)?.optJSONObject("function")?.optString("name")
        }
        if (config.usesHostedWebSearch && request.purpose.allowsTools) available += "hosted_web_search"
        var messages = JSONArray()
        for (index in 0 until request.messages.length()) {
            val message = request.messages.optJSONObject(index) ?: continue
            val requires = message.optJSONArray(PromptMessageFactory.REQUIRED_TOOLS)
            val requiresAny = message.optJSONArray(PromptMessageFactory.ANY_TOOLS)
            val allOk = requires == null || (0 until requires.length()).all { requires.getString(it) in available }
            val anyOk = requiresAny == null || (0 until requiresAny.length()).any { requiresAny.getString(it) in available }
            if (allOk && anyOk) {
                messages.put(if (requires == null && requiresAny == null) message else JSONObject(message.toString()).apply {
                    remove(PromptMessageFactory.REQUIRED_TOOLS)
                    remove(PromptMessageFactory.ANY_TOOLS)
                    if (!local) remove(LocalTextToolProtocol.LOCAL_HINT_TOOL)
                })
            }
        }
        if (promptInjection.regexRules.isNotEmpty()) {
            messages = PromptRuntimeHooks.applySystemPromptRegex(messages, promptInjection.regexRules)
        }
        val adjustedTools = if (promptInjection.regexRules.isNotEmpty() && tools.length() > 0) {
            PromptRuntimeHooks.applyToolDescriptionRegex(tools, promptInjection.regexRules)
        } else {
            tools
        }
        val projection = PromptAssembler.assemble(
            source = messages,
            toolsForRequest = adjustedTools,
            permitted = if (adjustedTools === tools) tools else request.copy(tools = adjustedTools).effectiveTools,
            resolved = promptInjection,
            budget = AgentModelContextBudgetPolicy.forCompaction(
                config.knownContextWindow ?: if (local) 4096 else null,
                compactionThresholdPercent,
            ),
            acceptsSteering = request.purpose.acceptsSteering,
            openChat = !local && config.providerType == ProviderTypes.OPENAI_COMPATIBLE &&
                config.openAiEndpointMode != OpenAiEndpointMode.RESPONSES,
            localProjection = if (local) { input, schema ->
                LocalTextToolProtocol.projectMessages(input, schema, config.knownContextWindow).first
            } else null,
        )
        return request.copy(messages = projection.messages, tools = projection.tools, assembly = projection.assembly)
    }
}
