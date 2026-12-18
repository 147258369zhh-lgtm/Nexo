package io.github.mangi.nexo.agent.model

import java.io.InputStream
import io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER
import java.util.UUID
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Provider JSON 与 Nexo 稳定会话 DTO 之间的转换；脱敏不改变普通文本与工具批次。 */
object AgentConversationCodec {
    enum class Origin { FILE_CONTENT, WEB_CONTENT, EXTERNAL_TOOL, SENSITIVE_RESULT }
    const val HISTORY_ORIGINS = "_nexo_data_origins"
    private val ORIGIN_NAMES = Origin.entries.mapTo(hashSetOf()) { it.name }

    fun readOrigins(message: JSONObject): Set<String> {
        val names = message.optJSONArray(HISTORY_ORIGINS) ?: return emptySet()
        return (0 until minOf(names.length(), ORIGIN_NAMES.size))
            .mapNotNullTo(linkedSetOf()) { index -> names.optString(index).takeIf(ORIGIN_NAMES::contains) }
    }

    fun readPluginRequestIds(json: JSONObject, key: String): Set<String> {
        val ids = json.optJSONArray(key) ?: return emptySet()
        return (0 until ids.length()).mapNotNullTo(linkedSetOf()) { index ->
            val id = ids.opt(index) as? String ?: return@mapNotNullTo null
            id.takeIf { it.length == 36 && runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false) }
        }
    }

    const val PLUGIN_SOURCES = "_nexo_source_plugin_ids"
    const val PLUGIN_SOURCE_REQUESTS = "_nexo_source_plugin_request_ids"
    const val TOOL_BOUNDARY_SENSITIVE = "_nexo_boundary_sensitive"
    private const val IMAGE_OMITTED_TEXT = "[图片观察已在当前回合使用，未写入持久会话]"
    private const val SENSITIVE_TOOL_OMITTED_TEXT =
        "[敏感工具参数与原始结果仅供当前回合使用，未写入持久会话]"
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun encodeTranscriptForStorage(messages: List<ConversationMessage>): String =
        json.encodeToString(messages.map(::sanitizeMessage))

    fun encodeConversationCheckpoint(messages: List<ConversationMessage>): String =
        encodeTranscriptForStorage(messages)

    fun decodeTranscript(raw: String?): List<ConversationMessage> =
        if (raw.isNullOrBlank()) {
            emptyList()
        } else {
            json.decodeFromString<List<ConversationMessage>>(raw)
        }

    @OptIn(ExperimentalSerializationApi::class)
    fun decodeTranscript(input: InputStream): List<ConversationMessage> =
        json.decodeFromStream(input)

    fun toJsonObject(message: ConversationMessage): JSONObject =
        JSONObject()
            .put("role", message.role)
            .also { target ->
                if (message.messageId.isNotBlank()) target.put("_nexo_message_id", message.messageId)
                if (message.historyRunId.isNotEmpty()) target.put("_nexo_history_run", message.historyRunId)
                message.onDeviceOnly?.let { target.put("_nexo_history_local", it) }
                // Restored history may strengthen the boundary, but must not opt out of classification.
                if (message.boundarySensitive == true) target.put(TOOL_BOUNDARY_SENSITIVE, true)
                if (message.dataOrigins.isNotEmpty()) target.put(HISTORY_ORIGINS, JSONArray(message.dataOrigins.sorted()))
                writePluginSources(target, message.sourcePluginIds, message.sourcePluginRequestIds)
                if (message.contextSummary) target.put("_nexo_context_summary", true)
                if (message.compactedUserTurns > 0) target.put("_nexo_compacted_users", message.compactedUserTurns)
                if (message.summaryThroughUserTurn > 0) target.put("_nexo_summary_through_user", message.summaryThroughUserTurn)
                when {
                    message.contentJson.isNotBlank() ->
                        target.put("content", JSONTokener(message.contentJson).nextValue())
                    else -> target.put("content", message.content)
                }
                if (message.toolCallId.isNotBlank()) {
                    target.put("tool_call_id", message.toolCallId)
                }
                if (message.reasoningContent.isNotBlank()) {
                    target.put("reasoning_content", message.reasoningContent)
                }
                if (message.toolCallsJson.isNotBlank()) {
                    target.put("tool_calls", JSONTokener(message.toolCallsJson).nextValue())
                }
                if (message.imageRefs.isNotEmpty()) {
                    target.put("_nexo_image_refs", JSONArray(message.imageRefs))
                }
                if (message.sourceModelKey.isNotBlank()) {
                    target.put("_nexo_source_model", message.sourceModelKey)
                }
            }

    fun fromJsonObject(message: JSONObject): ConversationMessage {
        val contentValue = message.opt("content")
        return ConversationMessage(
            messageId = message.optString("_nexo_message_id"),
            historyRunId = message.optString("_nexo_history_run"),
            onDeviceOnly = message.opt("_nexo_history_local") as? Boolean,
            dataOrigins = readOrigins(message),
            sourcePluginIds = message.optJSONArray(PLUGIN_SOURCES)?.let { ids ->
                (0 until ids.length()).mapNotNull { ids.opt(it) as? String }.toSet()
            }.orEmpty(),
            sourcePluginRequestIds = readPluginRequestIds(message, PLUGIN_SOURCE_REQUESTS),
            boundarySensitive = message.opt(TOOL_BOUNDARY_SENSITIVE) as? Boolean,
            role = message.optString("role"),
            contextSummary = message.optBoolean("_nexo_context_summary"),
            compactedUserTurns = message.optInt("_nexo_compacted_users"),
            summaryThroughUserTurn = message.optInt("_nexo_summary_through_user"),
            content = (contentValue as? String).orEmpty(),
            contentJson = if (
                contentValue == null ||
                contentValue == JSONObject.NULL ||
                contentValue is String
            ) {
                ""
            } else {
                contentValue.toString()
            },
            toolCallId = message.optString("tool_call_id"),
            reasoningContent = message.optString("reasoning_content"),
            toolCallsJson = message.optJSONArray("tool_calls")?.toString().orEmpty(),
            imageRefs = message.optJSONArray("_nexo_image_refs")?.let { refs ->
                (0 until refs.length()).mapNotNull { idx ->
                    (refs.opt(idx) as? String)?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("data:", true) }
                }.distinct().take(8)
            }.orEmpty(),
            sourceModelKey = message.optString("_nexo_source_model"),
        )
    }

    fun isActualUserInput(message: JSONObject): Boolean =
        io.github.mangi.nexo.agent.prompt.PromptAssembler.isActualUserInput(message)

    fun writePluginSources(message: JSONObject, ids: Set<String>, requestIds: Set<String> = emptySet()) {
        if (ids.isNotEmpty()) message.put(PLUGIN_SOURCES, JSONArray(ids.sorted()))
        if (requestIds.isNotEmpty()) message.put(PLUGIN_SOURCE_REQUESTS, JSONArray(requestIds.sorted()))
    }

    fun durableUserMessage(
        text: String,
        images: List<AgentToolProtocol.ModelImage>,
    ): ConversationMessage = durableMessage(userMessage(text, images))

    fun userTextMessage(text: String): JSONObject =
        JSONObject()
            .put("role", "user")
            .put("content", text)

    fun userMessage(
        text: String,
        images: List<AgentToolProtocol.ModelImage>,
    ): JSONObject {
        if (images.isEmpty()) return userTextMessage(text)

        val content = JSONArray().put(
            JSONObject()
                .put("type", "text")
                .put("text", text)
        )
        images.forEach { image ->
            require(image.reference.isProviderImageReference()) {
                "模型图片尚未在 Agent Runtime 中物化"
            }
            content.put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", image.reference))
            )
        }
        return JSONObject()
            .put("role", "user")
            .put("content", content)
    }

    private fun String.isProviderImageReference(): Boolean =
        startsWith("https://", ignoreCase = true) ||
            startsWith("http://", ignoreCase = true) ||
            startsWith("data:image/", ignoreCase = true)

    fun assistantHistoryMessage(
        source: JSONObject,
        toolCalls: List<AgentToolProtocol.ToolCall>,
    ): JSONObject =
        JSONObject()
            .put("role", "assistant")
            .put("content", source.opt("content") ?: JSONObject.NULL)
            .also { message ->
                if (toolCalls.isNotEmpty()) {
                    message.put(
                        "tool_calls",
                        JSONArray().also { array ->
                            toolCalls.forEach { call -> array.put(call.toHistoryJson()) }
                        },
                    )
                }
                if (source.has("reasoning_content") && !source.isNull("reasoning_content")) {
                    message.put("reasoning_content", source.optString("reasoning_content"))
                }
                ResponsesEphemeralState.copyOutputItems(source, message)
                AnthropicEphemeralState.copyContentBlocks(source, message)
                GeminiEphemeralState.copyAssistantState(source, message)
            }

    fun toolResultMessage(
        toolCall: AgentToolProtocol.ToolCall,
        result: AgentToolProtocol.ToolResult,
    ): JSONObject =
        JSONObject()
            .put("role", "tool")
            .put("tool_call_id", toolCall.id)
            .put("content", result.content)
            .also { message -> result.boundarySensitive?.let { message.put(TOOL_BOUNDARY_SENSITIVE, it) } }

    // Only provider responses use this path. Persisted history keeps its original tool/result pairs.
    fun parseLiveToolCalls(message: JSONObject, endpoint: EndpointKind): List<AgentToolProtocol.ToolCall> {
        val calls = AgentToolProtocol.parseToolCalls(message, preserveInvalidShape = true)
        val raw = message.optJSONArray("tool_calls") ?: return calls
        val seen = mutableMapOf<String, AgentToolProtocol.ToolCall>()
        return calls.filterIndexed { index, call ->
            val row = raw.optJSONObject(index) ?: return@filterIndexed true
            val providerId = row.optString(PROVIDER_TOOL_CALL_ID).ifBlank { row.optString("id") }
            if (providerId.isBlank()) return@filterIndexed true
            val first = seen.putIfAbsent(providerId, call) ?: return@filterIndexed true
            val sameArguments = first.argumentsJson == call.argumentsJson || run {
                val digest = io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
                    .canonicalArgumentsDigest(first.argumentsJson)
                digest.isNotEmpty() && digest == io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
                    .canonicalArgumentsDigest(call.argumentsJson)
            }
            // Stateful providers can require the exact original function call payload on continuation.
            if (endpoint != EndpointKind.CHAT_COMPLETIONS || first.name != call.name ||
                first.invalidArgumentShape != call.invalidArgumentShape || !sameArguments) {
                throw AgentModelFailure("MODEL_TOOL_CALL_ID_CONFLICT", false,
                    "模型返回了无法安全确认的重复工具调用，本批工具未执行。")
            }
            false
        }
    }

    const val PROVIDER_TOOL_CALL_ID = PROVIDER_TOOL_CALL_ID_KEY

    fun parseToolCalls(message: JSONObject): List<AgentToolProtocol.ToolCall> =
        AgentToolProtocol.parseToolCalls(message)

    private fun AgentToolProtocol.ToolCall.toHistoryJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", name)
                    .put("arguments", argumentsJson),
            )

    fun transcript(
        messages: JSONArray,
        startIndex: Int,
        sensitiveToolCallIds: Set<String> = emptySet(),
    ): List<ConversationMessage> {
        val redactedIds = sensitiveToolCallIds.toMutableSet()
        for (index in startIndex until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            parseToolCalls(message).filter { AgentSensitiveToolPolicy.isSensitive(it.name, it.argumentsJson) }
                .forEach { redactedIds += it.id }
        }
        return buildList {
            for (index in startIndex until messages.length()) {
                messages.optJSONObject(index)
                    ?.takeUnless { it.optBoolean(PROMPT_INJECTION_MARKER) }
                    ?.let { redactSensitiveToolData(it, redactedIds) }
                    ?.let(::fromJsonObject)
                    ?.let(::sanitizeMessage)
                    ?.let(::add)
            }
        }
    }

    private fun redactSensitiveToolData(
        source: JSONObject,
        sensitiveToolCallIds: Set<String>,
    ): JSONObject {
        if (sensitiveToolCallIds.isEmpty()) return source
        val copy = JSONObject(source.toString())
        if (
            copy.optString("role") == "tool" &&
            copy.optString("tool_call_id") in sensitiveToolCallIds
        ) {
            copy.put("content", SENSITIVE_TOOL_OMITTED_TEXT)
        }
        val calls = copy.optJSONArray("tool_calls") ?: return copy
        for (index in 0 until calls.length()) {
            val call = calls.optJSONObject(index) ?: continue
            if (call.optString("id") !in sensitiveToolCallIds) continue
            call.optJSONObject("function")
                ?.put("arguments", JSONObject().put("redacted", true).toString())
        }
        return copy
    }

    fun durableMessage(message: JSONObject): ConversationMessage =
        sanitizeMessage(fromJsonObject(message))

    fun encodedSize(messages: List<ConversationMessage>): Int =
        json.encodeToString(messages).length

    private fun sanitizeMessage(
        message: ConversationMessage,
    ): ConversationMessage =
        message.copy(
            role = message.role,
            content = OtpPlaceholderVault.Default.redactForPersistence(message.content),
            contentJson = OtpPlaceholderVault.Default.redactForPersistence(sanitizeContentJson(message.contentJson)),
            toolCallId = message.toolCallId,
            reasoningContent = OtpPlaceholderVault.Default.redactForPersistence(message.reasoningContent),
            toolCallsJson = OtpPlaceholderVault.Default.redactForPersistence(message.toolCallsJson),
            imageRefs = message.imageRefs
                .map(String::trim)
                .filter { it.isNotEmpty() && !it.startsWith("data:", ignoreCase = true) }
                .distinct()
                .take(8),
            sourceModelKey = message.sourceModelKey.trim().take(256),
        )

    private fun sanitizeContentJson(raw: String): String {
        if (raw.isBlank()) return ""
        val content = runCatching { JSONTokener(raw).nextValue() }.getOrNull()
        val sanitized = when (content) {
            is JSONArray -> sanitizeContentArray(content)
            is JSONObject -> sanitizeContentObject(content)
            else -> return ""
        }
        return sanitized.toString()
    }

    private fun sanitizeContentArray(source: JSONArray): JSONArray {
        val target = JSONArray()
        var omittedImage = false
        for (index in 0 until source.length()) {
            val item = source.optJSONObject(index) ?: continue
            if (item.optString("type") in setOf("image_url", "input_image", "image") || item.has("source")) {
                omittedImage = true
                continue
            }
            target.put(sanitizeContentObject(item))
        }
        if (omittedImage) {
            target.put(JSONObject().put("type", "text").put("text", IMAGE_OMITTED_TEXT))
        }
        return target
    }

    private fun sanitizeContentObject(source: JSONObject): JSONObject =
        JSONObject(source.toString()).also { target ->
            target.remove("image_url")
            target.remove("source")
            if (target.has("text")) {
                target.put("text", target.optString("text"))
            }
        }

}
