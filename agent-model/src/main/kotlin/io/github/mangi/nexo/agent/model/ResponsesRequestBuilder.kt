package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject

object ResponsesRequestBuilder {
    fun build(
        config: ModelConfig,
        messages: JSONArray,
        tools: JSONArray,
    ): JSONObject {
        val sanitized = if (config.supportsTools) ProviderToolSchemas.projectUnionTypes(AgentToolSchema.sanitizeFunctionCatalog(tools)) else JSONArray()
        return OpenAiResponsesRequest.build(
            options = OpenAiResponsesRequestOptions(
                model = config.model,
                instructions = OpenAiRequestMessages.responsesInstructions(messages).ifBlank { config.systemPrompt },
                extraBodyJson = config.extraBodyJson,
                hostedWebSearchEnabled = config.usesHostedWebSearch,
                mergeCustomBody = { RequestBodyMerge.mergeCustomBody(it, config.customBody) },
                applyModelPolicy = { request ->
                    ProviderReasoning.applyResponsesRequest(request, config)
                    CodexResponsesRequest.configure(request, config)
                },
            ),
            messages = messages,
            sanitizedTools = sanitized,
        )
    }
}
