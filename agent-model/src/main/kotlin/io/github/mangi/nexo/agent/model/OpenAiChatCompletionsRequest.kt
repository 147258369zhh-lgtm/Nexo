package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject

class OpenAiChatCompletionsRequestOptions(
    val model: String,
    val includeStreamUsage: Boolean,
    val extraBodyJson: String = "",
    val enforceSubscriptionPayload: Boolean = false,
    val mergeCustomBody: (JSONObject) -> Unit = {},
    val applyModelPolicy: (JSONObject) -> Unit = {},
    val mistralEndpoint: Boolean = false,
)

object OpenAiChatCompletionsRequest {
    private val mistralFamily = Regex(
        "(^|[/_.:-])(mistral|mixtral|codestral|magistral|ministral|devstral|pixtral|voxtral)([0-9/_.:-]|$)",
        RegexOption.IGNORE_CASE,
    )

    fun build(
        options: OpenAiChatCompletionsRequestOptions,
        messages: JSONArray,
        usableTools: JSONArray,
    ): JSONObject {
        return JSONObject()
            .put("model", options.model)
            .put("stream", true)
            .put("messages", OpenAiRequestMessages.forChatCompletions(messages))
            .also { request ->
                if (usableTools.length() > 0) {
                    request.put("tools", usableTools)
                    request.put("tool_choice", "auto")
                }
                if (options.includeStreamUsage) {
                    request.put("stream_options", JSONObject().put("include_usage", true))
                }
                mergeExtraBody(request, options.extraBodyJson)
                options.mergeCustomBody(request)
                options.applyModelPolicy(request)
                if (options.enforceSubscriptionPayload) {
                    // 代理按请求头路由模型，正文必须与同一配置一致，并保持订阅所需的流式调用。
                    request.put("model", options.model)
                    request.put("stream", true)
                    request.put("messages", OpenAiRequestMessages.forChatCompletions(messages))
                    if (usableTools.length() > 0) {
                        request.put("tools", usableTools)
                        request.put("tool_choice", "auto")
                    } else {
                        request.remove("tools")
                        request.remove("tool_choice")
                    }
                }
                if (options.mistralEndpoint || mistralFamily.containsMatchIn(request.optString("model"))) {
                    request.optJSONArray("messages")?.let(ChatToolCallHistory::projectMistralIds)
                }
            }
    }

    fun referencedToolCallIds(messages: JSONArray, payload: JSONObject): Set<String> =
        ChatToolCallHistory.referencedIds(messages) +
            payload.optJSONArray("messages")?.let(ChatToolCallHistory::referencedIds).orEmpty()

    private fun mergeExtraBody(request: JSONObject, extraBodyJson: String) {
        if (extraBodyJson.isBlank()) return
        val extraBody = JSONObject(extraBodyJson)
        extraBody.keys().forEach { key ->
            request.put(key, extraBody.get(key))
        }
    }
}
