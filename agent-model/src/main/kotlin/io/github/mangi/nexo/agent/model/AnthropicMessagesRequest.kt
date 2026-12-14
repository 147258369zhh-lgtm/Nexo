package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject

class AnthropicMessagesRequestOptions(
    val model: String,
    val applyModelPolicy: (JSONObject) -> Unit = {},
)

object AnthropicMessagesRequest {
    private const val DEFAULT_MAX_TOKENS = 4096
    private const val ADAPTIVE_MODEL_DEFAULT_MAX_TOKENS = 16_384
    private val TOP_LEVEL_COMBINATORS = listOf("oneOf", "anyOf", "allOf")
    private const val TRANSIENT_BLOCK = "_nexo_transient"
    private const val PREFILL_MESSAGE = "_nexo_prefill_message"

    fun build(
        options: AnthropicMessagesRequestOptions,
        messages: JSONArray,
        tools: JSONArray
    ): JSONObject {
        val systemParts = mutableListOf<String>()
        val anthropicMessages = JSONArray()
        // 当前轮（最后一条真实用户消息之后）的助手消息都原样带回签名块：工具循环中逐轮保持
        // 同一前缀，缓存才能在每一轮续用；更早轮次统一去掉思考，形态在各轮之间同样稳定。
        val currentTurnStart = (messages.length() - 1 downTo 0).firstOrNull { index ->
            messages.optJSONObject(index)?.let {
                it.optString("role") == "user" && !it.optBoolean("_nexo_observation") &&
                    !it.optBoolean("_nexo_context_summary") && !it.optBoolean("_nexo_prompt_injection")
            } == true
        } ?: -1
        val lastObjectIndex = (messages.length() - 1 downTo 0).firstOrNull { messages.optJSONObject(it) != null } ?: -1
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            when (message.optString("role")) {
                "system", "developer" -> providerMessageText(message.opt("content"))
                    .takeIf { it.isNotBlank() }
                    ?.let(systemParts::add)
                "user" -> appendTurn(
                    anthropicMessages,
                    "user",
                    convertUserContent(message.opt("content")).also { blocks ->
                        if (message.optBoolean("_nexo_observation")) {
                            for (block in 0 until blocks.length()) blocks.optJSONObject(block)?.put(TRANSIENT_BLOCK, true)
                        }
                    },
                )
                "assistant" -> {
                    val kind = message.optString("_nexo_injection_kind")
                    val isInjected = message.optBoolean("_nexo_prompt_injection")
                    val isInjectedPrefill = isInjected && (kind.isEmpty() || kind == "prefill")
                    if (isInjectedPrefill && index != lastObjectIndex) continue
                    val blocks = convertAssistantContent(message, index > currentTurnStart && !isInjected)
                    if (isInjected) {
                        for (block in 0 until blocks.length()) blocks.optJSONObject(block)?.put(TRANSIENT_BLOCK, true)
                    }
                    appendTurn(anthropicMessages, "assistant", blocks, isPrefill = isInjectedPrefill)
                }
                "tool" -> appendTurn(
                    anthropicMessages,
                    "user",
                    JSONArray().put(
                        JSONObject()
                            .put("type", "tool_result")
                            .put("tool_use_id", message.optString("tool_call_id"))
                            .put("content", message.optString("content"))
                    ),
                )
            }
        }
        // Anthropic Messages API requires messages[0].role == "user". Compacted histories or
        // assistant-leading transcripts must never be sent with messages[0].role == "assistant".
        val normalizedMessages = if (
            anthropicMessages.length() > 0 &&
            anthropicMessages.optJSONObject(0)?.optString("role") != "user"
        ) {
            JSONArray().apply {
                put(
                    JSONObject()
                        .put("role", "user")
                        .put(
                            "content",
                            JSONArray().put(
                                JSONObject()
                                    .put("type", "text")
                                    .put("text", "[Nexo 对话上下文续接：请基于以下已压缩的历史摘要继续处理。]"),
                            ),
                        ),
                )
                for (i in 0 until anthropicMessages.length()) {
                    put(anthropicMessages.get(i))
                }
            }
        } else {
            anthropicMessages
        }

        return JSONObject()
            .put("model", options.model)
            .put("max_tokens", defaultMaxTokens(options.model))
            .put("stream", true)
            .put("messages", normalizedMessages)
            .also { request ->
                val system = systemParts.joinToString("\n\n").trim()
                if (system.isNotBlank()) {
                    request.put("system", JSONArray().put(cacheBreakpoint(JSONObject().put("type", "text").put("text", system))))
                }
                convertTools(tools)?.let { converted ->
                    converted.optJSONObject(converted.length() - 1)?.let(::cacheBreakpoint)
                    request.put("tools", converted)
                }
                markConversationBreakpoint(normalizedMessages)
                options.applyModelPolicy(request)
            }
    }

    /**
     * Anthropic 只缓存显式标记的前缀。工具目录与系统提示各设一个断点，跨会话复用；
     * 最后一条消息再设一个随轮前移的断点，下一轮按最长匹配前缀读取，覆盖整个工具循环。
     */
    private fun cacheBreakpoint(block: JSONObject): JSONObject =
        block.put("cache_control", JSONObject().put("type", "ephemeral"))

    private fun markConversationBreakpoint(messages: JSONArray) {
        val lastIndex = messages.length() - 1
        if (lastIndex < 0) return
        val lastMessage = messages.optJSONObject(lastIndex)
        // Do not place cache_control on a trailing assistant prefill; fall back to the preceding turn.
        val candidateIndex = if (lastMessage?.optBoolean(PREFILL_MESSAGE) == true) lastIndex - 1 else lastIndex
        if (candidateIndex >= 0) {
            val content = messages.optJSONObject(candidateIndex)?.optJSONArray("content")
            val blocks = if (content != null) (0 until content.length()).mapNotNull(content::optJSONObject) else emptyList()
            // 观察截图只活一轮，断点落在它之前才能被下一轮命中；思考块不可标记，空文本标记会被拒绝。
            val target = blocks.lastOrNull { block ->
                !block.optBoolean(TRANSIENT_BLOCK) && when (block.optString("type")) {
                    "text" -> block.optString("text").isNotEmpty()
                    "image", "tool_result", "tool_use", "document" -> true
                    else -> false
                }
            }
            target?.let(::cacheBreakpoint)
        }
        // 标记只服务于选断点，发送前从所有消息中清除。
        for (message in 0 until messages.length()) {
            val msg = messages.optJSONObject(message) ?: continue
            msg.remove(PREFILL_MESSAGE)
            val blocksOfMessage = msg.optJSONArray("content") ?: continue
            for (block in 0 until blocksOfMessage.length()) blocksOfMessage.optJSONObject(block)?.remove(TRANSIENT_BLOCK)
        }
    }

    /**
     * 同一批工具结果、随后的观察图片与用户补充必须落在同一条 user 消息里，且 tool_result 在前。
     * 官方接口会合并连续同角色消息，但兼容端点不一定这样做，会把第二条 tool_result 判为孤立块。
     */
    private fun appendTurn(target: JSONArray, role: String, content: JSONArray, isPrefill: Boolean = false) {
        val previous = target.optJSONObject(target.length() - 1)
        if (previous?.optString("role") != role) {
            val turn = JSONObject().put("role", role).put("content", content)
            if (isPrefill) turn.put(PREFILL_MESSAGE, true)
            target.put(turn)
            return
        }
        val merged = previous.getJSONArray("content")
        for (index in 0 until content.length()) merged.put(content.get(index))
        if (isPrefill) previous.put(PREFILL_MESSAGE, true)
    }

    private fun defaultMaxTokens(model: String): Int =
        if (model.trim().lowercase() in setOf("claude-fable-5-1", "claude-opus-5-5")) {
            ADAPTIVE_MODEL_DEFAULT_MAX_TOKENS
        } else {
            DEFAULT_MAX_TOKENS
        }

    private fun convertUserContent(content: Any?): JSONArray =
        when (content) {
            is JSONArray -> JSONArray().also { out ->
                for (index in 0 until content.length()) {
                    val item = content.optJSONObject(index) ?: continue
                    when (item.optString("type")) {
                        "text" -> item.optString("text")
                            .takeIf { it.isNotBlank() }
                            ?.let { out.put(JSONObject().put("type", "text").put("text", it)) }
                        "image_url" -> convertImageBlock(item)?.let(out::put)
                    }
                }
                if (out.length() == 0) out.put(JSONObject().put("type", "text").put("text", ""))
            }
            else -> JSONArray().put(JSONObject().put("type", "text").put("text", providerMessageText(content)))
        }

    private fun convertAssistantContent(message: JSONObject, preserveOpaque: Boolean): JSONArray {
        if (preserveOpaque) {
            AnthropicEphemeralState.contentBlocks(message)?.let { return JSONArray(it.toString()) }
        }
        val content = JSONArray()
        providerMessageText(message.opt("content"))
            .takeIf { it.isNotBlank() && it != "null" }
            ?.let { content.put(JSONObject().put("type", "text").put("text", it)) }
        val toolCalls = message.optJSONArray("tool_calls")
        if (toolCalls != null) {
            for (index in 0 until toolCalls.length()) {
                val toolCall = toolCalls.optJSONObject(index) ?: continue
                val function = toolCall.optJSONObject("function") ?: continue
                content.put(
                    JSONObject()
                        .put("type", "tool_use")
                        .put("id", toolCall.optString("id").ifBlank { "tool_call_$index" })
                        .put("name", function.optString("name"))
                        .put("input", parseAnthropicJsonObject(function.optString("arguments")))
                )
            }
        }
        if (content.length() == 0) {
            content.put(JSONObject().put("type", "text").put("text", ""))
        }
        return content
    }

    private fun convertTools(tools: JSONArray): JSONArray? {
        if (tools.length() == 0) return null
        val converted = JSONArray()
        for (index in 0 until tools.length()) {
            val item = tools.optJSONObject(index) ?: continue
            val function = item.optJSONObject("function") ?: continue
            val name = function.optString("name")
            if (name.isBlank()) continue
            converted.put(
                JSONObject()
                    .put("name", name)
                    .put("description", function.optString("description"))
                    .put("input_schema", inputSchema(function.optJSONObject("parameters")))
            )
        }
        return converted.takeIf { it.length() > 0 }
    }

    /**
     * input_schema 顶层不接受 oneOf/anyOf/allOf，否则整个请求 400。只在发送副本上移除；
     * 参数交给对应工具执行，执行结果随工具回合返回模型。
     */
    private fun inputSchema(parameters: JSONObject?): JSONObject {
        parameters ?: return JSONObject().put("type", "object")
        if (TOP_LEVEL_COMBINATORS.none(parameters::has)) return parameters
        return JSONObject(parameters.toString()).apply { TOP_LEVEL_COMBINATORS.forEach(::remove) }
    }

    private fun convertImageBlock(item: JSONObject): JSONObject? {
        val url = item.optJSONObject("image_url")?.optString("url").orEmpty()
        if (!url.startsWith("data:", ignoreCase = true)) return null
        val comma = url.indexOf(',')
        if (comma <= 5) return null
        val meta = url.substring(5, comma)
        val mediaType = meta.substringBefore(';').ifBlank { "image/png" }
        val data = url.substring(comma + 1)
        return JSONObject()
            .put("type", "image")
            .put(
                "source",
                JSONObject()
                    .put("type", "base64")
                    .put("media_type", mediaType)
                    .put("data", data)
            )
    }
}

internal fun parseAnthropicJsonObject(raw: String): JSONObject =
    runCatching { JSONObject(raw.ifBlank { "{}" }) }.getOrDefault(JSONObject())
