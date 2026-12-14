package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentBillingTokens
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import java.io.InputStream
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Keeps the provider's original ID when a duplicate must receive a local wire ID. */
const val PROVIDER_TOOL_CALL_ID_KEY = "_nexo_provider_tool_call_id"

internal object OpenAiChatCompletionsDecoder {
    private const val MAX_ERROR_CHARS = 600
    private const val MAX_CONSECUTIVE_TOOL_ARG_WHITESPACE = 32_768

    fun readStreaming(
        stream: InputStream?,
        checkActive: () -> Unit,
        existingToolCallIds: Set<String>,
        onEvent: (ProviderEvent) -> Unit,
        audioOutputFormat: String = "wav",
    ): JSONObject {
        if (stream == null) error("模型接口未返回响应流")
        val content = StringBuilder()
        val reasoningContent = StringBuilder()
        val toolCalls = linkedMapOf<Int, StreamingToolCall>()
        val media = JSONArray()
        val audioData = StringBuilder()
        var audioFormat = audioOutputFormat
        var usage: AgentTokenUsage? = null
        var sawStreamData = false
        var sawDone = false
        var finishReason: String? = null
        var nextContentIndex = 0
        var activeVisibleBlock: StreamingVisibleBlock? = null
        val toolArgWhitespaceRun = hashMapOf<Int, Int>()

        fun finishActiveVisibleBlock() {
            val block = activeVisibleBlock ?: return
            onEvent(
                ProviderEvent.BlockEnd(
                    kind = block.kind,
                    index = block.contentIndex,
                    content = block.content.toString(),
                )
            )
            activeVisibleBlock = null
        }

        fun appendVisibleDelta(kind: AssistantBlockKind, delta: String) {
            if (delta.isEmpty()) return
            var block = activeVisibleBlock
            if (block?.kind != kind) {
                finishActiveVisibleBlock()
                block = StreamingVisibleBlock(
                    kind = kind,
                    contentIndex = nextContentIndex++,
                ).also { created ->
                    activeVisibleBlock = created
                    onEvent(ProviderEvent.BlockStart(kind, created.contentIndex))
                }
            }
            block.content.append(delta)
            onEvent(ProviderEvent.BlockDelta(kind, block.contentIndex, delta))
        }

        readProviderSse(stream, checkActive) { _, data ->
            sawStreamData = true
            val payload = data.trim()
            if (payload == "[DONE]") {
                sawDone = true
                return@readProviderSse false
            }
            val chunk = try {
                JSONObject(payload)
            } catch (malformed: org.json.JSONException) {
                throw AgentModelFailure.incompleteStream("模型接口返回了不完整的 SSE 数据分片，正在重试。")
            }
            throwStreamingErrorIfPresent(chunk)
            parseUsage(chunk)?.let { parsedUsage ->
                usage = parsedUsage
                onEvent(ProviderEvent.Usage(parsedUsage))
            }
            val choices = chunk.optJSONArray("choices")
            if (choices == null || choices.length() == 0) return@readProviderSse true
            val choice = choices.optJSONObject(0) ?: return@readProviderSse true
            val reason = choice.optString("finish_reason")
            if (reason.isNotBlank() && reason != "null") {
                finishReason = reason
            }
            if (reason == "error") {
                error("模型接口 SSE 以 error 结束")
            }
            val delta = choice.optJSONObject("delta") ?: JSONObject()
            // Audio data is fragmented independently of the visible transcript text.
            delta.optJSONObject("audio")?.let { audio ->
                val data = audio.optString("data")
                if (audioData.length.toLong() + data.length > 12L * 1024 * 1024) {
                    throw AgentModelFailure("MODEL_MEDIA_INVALID", false, "模型返回的媒体超过保存容量限制。")
                }
                audioData.append(data)
                audio.optString("format").takeIf(String::isNotBlank)?.let { audioFormat = it }
                audio.optString("transcript").takeIf(String::isNotEmpty)?.let { transcript ->
                    content.append(transcript)
                    appendVisibleDelta(AssistantBlockKind.TEXT, transcript)
                }
            }
            ProviderMediaOutput.collect(delta.optJSONArray("content"), media)
            ProviderMediaOutput.collect(delta.optJSONArray("images"), media)
            val reasoningDelta = visibleReasoningDelta(delta)
            if (reasoningDelta.isNotEmpty()) {
                reasoningContent.append(reasoningDelta)
                appendVisibleDelta(AssistantBlockKind.THINKING, reasoningDelta)
            }
            if (delta.has("content") && !delta.isNull("content")) {
                val text = messageText(delta.opt("content"))
                if (text.isNotEmpty()) {
                    content.append(text)
                    appendVisibleDelta(AssistantBlockKind.TEXT, text)
                }
            }
            val deltaToolCalls = delta.optJSONArray("tool_calls") ?: JSONArray()
            if (deltaToolCalls.length() > 0) finishActiveVisibleBlock()
            for (i in 0 until deltaToolCalls.length()) {
                val item = deltaToolCalls.optJSONObject(i) ?: continue
                val index = item.optInt("index", i)
                val call = toolCalls.getOrPut(index) {
                    StreamingToolCall(
                        index = index,
                        contentIndex = nextContentIndex++,
                    ).also { created ->
                        onEvent(
                            ProviderEvent.BlockStart(
                                kind = AssistantBlockKind.TOOL_CALL,
                                index = created.contentIndex,
                            )
                        )
                    }
                }
                if (item.has("id") && !item.isNull("id")) {
                    item.optString("id").takeIf(String::isNotBlank)?.let { call.id = it }
                }
                if (item.has("type") && !item.isNull("type")) call.type = item.optString("type").ifBlank { "function" }
                val function = item.optJSONObject("function")
                val nameDelta = function?.takeIf { it.has("name") && !it.isNull("name") }?.optString("name").orEmpty()
                val argsDelta = function?.takeIf { it.has("arguments") && !it.isNull("arguments") }?.optString("arguments").orEmpty()
                if (nameDelta.isNotEmpty()) call.name.append(nameDelta)
                if (argsDelta.isNotEmpty()) call.arguments.append(argsDelta)
                if (argsDelta.isNotEmpty()) {
                    var wsRun = toolArgWhitespaceRun[index] ?: 0
                    for (ch in argsDelta) {
                        if (ch.isWhitespace()) {
                            wsRun += 1
                            if (wsRun >= MAX_CONSECUTIVE_TOOL_ARG_WHITESPACE) {
                                throw AgentModelFailure.incompleteStream("模型工具参数连续输出无效空白，已自动熔断并重试。")
                            }
                        } else {
                            wsRun = 0
                        }
                    }
                    toolArgWhitespaceRun[index] = wsRun
                    onEvent(
                        ProviderEvent.BlockDelta(
                            kind = AssistantBlockKind.TOOL_CALL,
                            index = call.contentIndex,
                            delta = argsDelta,
                        )
                    )
                }
            }
            if (finishReason != null) finishActiveVisibleBlock()
            true
        }

        if (!sawStreamData) throw AgentModelFailure.incompleteStream("模型接口未返回 SSE data chunk")
        if (!sawDone && finishReason == null) {
            val hasValidToolCalls = toolCalls.isNotEmpty() && toolCalls.values.all { tc ->
                val rawArgs = tc.arguments.toString().trim()
                tc.name.isNotBlank() && (rawArgs.isEmpty() || runCatching { JSONObject(rawArgs) }.isSuccess)
            }
            val hasUsableText = content.toString().isNotBlank()
            if (hasValidToolCalls) {
                finishReason = "tool_calls"
            } else if (hasUsableText && toolCalls.isEmpty()) {
                finishReason = "stop"
            } else {
                throw AgentModelFailure.incompleteStream("模型接口 SSE 流未正常结束")
            }
        }

        finishActiveVisibleBlock()
        resolveToolCallIds(toolCalls.values, existingToolCallIds)
        ProviderMediaOutput.add(media, audioData.toString(), ProviderMediaOutput.audioMime(audioFormat))
        toolCalls.values.sortedBy { it.contentIndex }.forEach { call ->
            onEvent(
                ProviderEvent.BlockEnd(
                    kind = AssistantBlockKind.TOOL_CALL,
                    index = call.contentIndex,
                    blockId = call.id,
                    name = call.name.toString().ifBlank { null },
                    content = call.arguments.toString(),
                )
            )
        }

        return JSONObject()
            .put("role", "assistant")
            .put("content", content.toString())
            .put("reasoning_content", reasoningContent.toString())
            .put("finish_reason", finishReason.orEmpty())
            .also { message -> ProviderMediaOutput.attach(message, media) }
            .also { message ->
                usage?.let { message.put("usage", it.toJson()) }
            }
            .also { message ->
                if (toolCalls.isNotEmpty()) {
                    message.put(
                        "tool_calls",
                        JSONArray().also { array ->
                            toolCalls.values.sortedBy { it.index }.forEach { call ->
                                array.put(call.toJson())
                            }
                        }
                    )
                }
            }
    }

    fun readNonStreaming(
        body: String,
        existingToolCallIds: Set<String>,
        onEvent: (ProviderEvent) -> Unit,
        audioOutputFormat: String = "wav",
    ): JSONObject {
        val root = JSONObject(body)
        root.optJSONObject("error")?.let { error ->
            throw AgentModelFailure.stream(
                error,
                "模型接口返回错误：${error.optString("message").ifBlank { "未提供错误信息" }.compactError()}",
            )
        }
        val choice = root.optJSONArray("choices")?.optJSONObject(0)
            ?: error("模型接口未返回 choices")
        val rawMessage = choice.optJSONObject("message")
            ?: error("模型接口未返回 assistant message")
        rawMessage.optJSONObject("audio")?.let { audio ->
            if (audio.optString("format").isBlank()) audio.put("format", audioOutputFormat)
        }
        val content = messageText(rawMessage.opt("content")).ifBlank { rawMessage.optJSONObject("audio")?.optString("transcript").orEmpty() }
        val reasoning = visibleReasoningDelta(rawMessage)
        var contentIndex = 0

        fun emitBlock(kind: AssistantBlockKind, value: String) {
            if (value.isEmpty()) return
            val index = contentIndex++
            onEvent(ProviderEvent.BlockStart(kind, index))
            onEvent(ProviderEvent.BlockDelta(kind, index, value))
            onEvent(ProviderEvent.BlockEnd(kind = kind, index = index, content = value))
        }

        emitBlock(AssistantBlockKind.THINKING, reasoning)
        emitBlock(AssistantBlockKind.TEXT, content)

        val calls = rawMessage.optJSONArray("tool_calls") ?: JSONArray()
        val normalizedCalls = JSONArray()
        val reservedIds = existingToolCallIds.toMutableSet()
        val idPrefix = "call_nexo_${UUID.randomUUID().toString().replace("-", "")}_"
        for (index in 0 until calls.length()) {
            val raw = calls.optJSONObject(index) ?: continue
            val function = raw.optJSONObject("function") ?: continue
            val requestedId = raw.optString("id").takeIf(String::isNotBlank)
            val id = requestedId?.takeIf(reservedIds::add)
                ?: generateSequence(0) { it + 1 }
                    .map { "$idPrefix$it" }
                    .first(reservedIds::add)
            val arguments = function.optString("arguments").ifBlank { "{}" }
            normalizedCalls.put(
                JSONObject()
                    .put("id", id)
                    .apply {
                        if (requestedId != null && requestedId != id) {
                            put(PROVIDER_TOOL_CALL_ID_KEY, requestedId)
                        }
                    }
                    .put("type", raw.optString("type").ifBlank { "function" })
                    .put(
                        "function",
                        JSONObject()
                            .put("name", function.optString("name"))
                            .put("arguments", arguments),
                    ),
            )
            val blockIndex = contentIndex++
            onEvent(ProviderEvent.BlockStart(kind = AssistantBlockKind.TOOL_CALL, index = blockIndex))
            onEvent(ProviderEvent.BlockDelta(AssistantBlockKind.TOOL_CALL, blockIndex, arguments))
            onEvent(
                ProviderEvent.BlockEnd(
                    kind = AssistantBlockKind.TOOL_CALL,
                    index = blockIndex,
                    blockId = id,
                    name = function.optString("name").ifBlank { null },
                    content = arguments,
                ),
            )
        }

        val usage = parseUsage(root)
        usage?.let { onEvent(ProviderEvent.Usage(it)) }
        return JSONObject()
            .put("role", "assistant")
            .put("content", content)
            .put("reasoning_content", reasoning)
            .put("finish_reason", choice.optString("finish_reason").ifBlank { "stop" })
            .also { message -> ProviderMediaOutput.attach(message, ProviderMediaOutput.collect(rawMessage)) }
            .also { message ->
                usage?.let { message.put("usage", it.toJson()) }
                if (normalizedCalls.length() > 0) message.put("tool_calls", normalizedCalls)
            }
    }

    private fun messageText(raw: Any?): String = when (raw) {
        is String -> raw
        is JSONArray -> buildString {
            for (index in 0 until raw.length()) {
                val part = raw.optJSONObject(index) ?: continue
                if (part.optString("type") in setOf("text", "output_text", "input_text")) {
                    append(part.optString("text"))
                }
            }
        }
        else -> ""
    }

    private fun resolveToolCallIds(calls: Collection<StreamingToolCall>, existingIds: Set<String>) {
        if (calls.isEmpty()) return
        val reservedIds = existingIds.toMutableSet().apply {
            calls.mapNotNullTo(this) { it.id }
        }
        val assignedIds = existingIds.toMutableSet()
        val prefix = "call_nexo_${UUID.randomUUID().toString().replace("-", "")}_"
        var nextId = 0
        // 先保留所有服务端 ID，再统一补齐；结束事件和历史必须使用同一个已定稿 ID。
        calls.sortedBy { it.index }.forEach { call ->
            if (call.id?.let(assignedIds::add) != true) {
                var generated: String
                do {
                    generated = "$prefix${nextId++}"
                } while (!reservedIds.add(generated))
                call.providerId = call.id
                call.id = generated
                assignedIds += generated
            }
        }
    }

    private data class StreamingToolCall(
        val index: Int,
        val contentIndex: Int,
        var id: String? = null,
        var providerId: String? = null,
        var type: String = "function",
        val name: StringBuilder = StringBuilder(),
        val arguments: StringBuilder = StringBuilder()
    ) {
        fun toJson(): JSONObject {
            val functionName = name.toString().trim()
            return JSONObject()
                .put("id", requireNotNull(id))
                .apply { providerId?.let { put(PROVIDER_TOOL_CALL_ID_KEY, it) } }
                .put("type", type.ifBlank { "function" })
                .put(
                    "function",
                    JSONObject()
                        .put("name", functionName)
                        .put("arguments", arguments.toString())
                )
        }
    }

    private data class StreamingVisibleBlock(
        val kind: AssistantBlockKind,
        val contentIndex: Int,
        val content: StringBuilder = StringBuilder(),
    )

    private fun visibleReasoningDelta(delta: JSONObject): String {
        // 同一分片的纯文本与结构化字段可重复携带相同思考，只消费一种表示。
        for (key in listOf("reasoning_content", "reasoning")) {
            (delta.opt(key) as? String)?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        val details = delta.optJSONArray("reasoning_details") ?: return ""
        return buildString {
            for (index in 0 until details.length()) {
                val detail = details.optJSONObject(index) ?: continue
                val key = when (detail.optString("type")) {
                    "reasoning.text" -> "text"
                    "reasoning.summary" -> "summary"
                    else -> continue
                }
                (detail.opt(key) as? String)?.let(::append)
            }
        }
    }

    private fun throwStreamingErrorIfPresent(chunk: JSONObject) {
        val streamError = chunk.optJSONObject("error") ?: return
        val code = streamError.opt("code")
            ?.toString()
            ?.takeIf { it.isNotBlank() && it != "null" }
        val errorType = streamError.optJSONObject("metadata")
            ?.optString("error_type")
            ?.takeIf { it.isNotBlank() && it != "null" }
        val context = listOfNotNull(
            code?.let { "code=$it" },
            errorType?.let { "type=$it" },
        ).joinToString(", ")
        val message = streamError.optString("message")
            .ifBlank { "未提供错误信息" }
            .compactError()
        throw AgentModelFailure.stream(
            streamError,
            "模型接口 SSE 返回错误${context.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()}：$message",
        )
    }

    private fun parseUsage(chunk: JSONObject): AgentTokenUsage? {
        val usage = chunk.optJSONObject("usage") ?: return null
        val upstreamCost = usage.firstDouble("cost", "total_cost", "response_cost")
            ?: chunk.firstDouble("cost", "response_cost")
        val upstreamCurrency = if (upstreamCost != null) {
            usage.optString("cost_currency").ifBlank { chunk.optString("cost_currency") }
                .trim().uppercase().takeIf { it.matches(Regex("[A-Z]{3}")) } ?: "USD"
        } else null
        return AgentTokenUsage(
            contextTokens = usage.firstInt("total_tokens"),
            inputTokens = usage.firstInt("prompt_tokens", "input_tokens"),
            outputTokens = usage.firstInt("completion_tokens", "output_tokens"),
            reasoningTokens = usage.firstNestedInt(
                "completion_tokens_details",
                "output_tokens_details",
                childKey = "reasoning_tokens"
            ),
            // 兼容端点各用各的字段：OpenAI 嵌套在 prompt_tokens_details，DeepSeek 为 prompt_cache_hit_tokens，
            // 部分端点直接放在顶层 cached_tokens。
            cachedTokens = usage.firstNestedInt(
                "prompt_tokens_details",
                childKey = "cached_tokens"
            ) ?: usage.firstInt("cache_read_input_tokens", "prompt_cache_hit_tokens", "cached_tokens"),
            billingBasis = AgentBillingTokens.OPENAI,
            upstreamCost = upstreamCost,
            upstreamCurrency = upstreamCurrency,
        ).takeUnless { it.isEmpty }
    }

    private fun JSONObject.firstDouble(vararg keys: String): Double? {
        for (key in keys) {
            if (!has(key) || isNull(key)) continue
            val value = when (val raw = opt(key)) {
                is Number -> raw.toDouble()
                is String -> raw.trim().toDoubleOrNull()
                else -> null
            }
            if (value != null && value.isFinite() && value >= 0.0) return value
        }
        return null
    }

    private fun JSONObject.firstInt(vararg keys: String): Int? {
        for (key in keys) {
            if (!has(key) || isNull(key)) continue
            val raw = opt(key)
            when (raw) {
                is Number -> return raw.toInt()
                is String -> raw.toIntOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun JSONObject.firstNestedInt(
        vararg parentKeys: String,
        childKey: String
    ): Int? {
        for (parentKey in parentKeys) {
            val parent = optJSONObject(parentKey) ?: continue
            parent.firstInt(childKey)?.let { return it }
        }
        return null
    }

    private fun AgentTokenUsage.toJson(): JSONObject =
        JSONObject().also { json ->
            contextTokens?.let { json.put("total_tokens", it) }
            inputTokens?.let { json.put("input_tokens", it) }
            outputTokens?.let { json.put("output_tokens", it) }
            reasoningTokens?.let { json.put("reasoning_tokens", it) }
            cachedTokens?.let { json.put("cached_tokens", it) }
        }

    private fun String.compactError(): String =
        replace('\n', ' ')
            .replace('\r', ' ')
            .let { if (it.length > MAX_ERROR_CHARS) it.take(MAX_ERROR_CHARS) + "..." else it }
}
