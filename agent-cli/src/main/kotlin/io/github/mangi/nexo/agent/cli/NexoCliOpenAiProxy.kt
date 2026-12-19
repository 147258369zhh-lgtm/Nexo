package io.github.mangi.nexo.agent.cli

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

data class OpenAiProxyReply(
    val statusCode: Int,
    val contentType: String = "application/json; charset=utf-8",
    val body: String,
    val exitCode: Int = if (statusCode in 200..299) 0 else 1,
)

interface OpenAiProxyBackend {
    suspend fun listModels(): List<CliModelDescriptor>
    suspend fun completeChat(request: CliLlmCompletionRequest): CliLlmCompletionResult
    suspend fun embed(text: String, modelId: String?, localOnly: Boolean): CliEmbeddingResult
}

/**
 * Scoped localhost OpenAI-compatible HTTP proxy (`GET /v1/models`, `POST /v1/chat/completions`,
 * `POST /v1/embeddings`) mounted by the CLI host.
 *
 * All requests are authenticated by the per-session constant-time Bearer token (`NEXO_OPENAI_API_KEY`
 * == `NEXO_CLI_TOKEN`) and evaluated by the host policy engine
 * BEFORE hitting this proxy — raw provider API keys NEVER leave the Android host process.
 */
class NexoCliOpenAiProxy(
    private val backend: OpenAiProxyBackend,
    private val clockEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
) {
    suspend fun handleModels(): OpenAiProxyReply = cliResult {
        val models = backend.listModels()
        val now = clockEpochSeconds()
        val data = JSONArray()
        val emitted = mutableSetOf<String>()
        fun addAlias(id: String, ownedBy: String) {
            if (emitted.add(id)) {
                data.put(
                    JSONObject()
                        .put("id", id)
                        .put("object", "model")
                        .put("created", now)
                        .put("owned_by", ownedBy),
                )
            }
        }
        addAlias("nexo-default", "nexo")
        if (models.any { it.isLocal && !it.isEmbedding }) {
            addAlias("nexo-local", "nexo-local")
        }
        models.forEach { m ->
            addAlias(m.id, if (m.isLocal) "nexo-local" else m.providerId.ifBlank { "nexo" })
        }
        val body = JSONObject()
            .put("object", "list")
            .put("data", data)
            .toString()
        OpenAiProxyReply(statusCode = 200, body = body)
    }.getOrElse {
        openAiError(500, "server_error", "models_failed", "Failed to list models")
    }

    suspend fun handleChatCompletions(rawBody: String): OpenAiProxyReply {
        val json = cliResult { JSONObject(rawBody) }.getOrNull()
            ?: return openAiError(400, "invalid_request_error", "invalid_json", "Request body must be valid JSON")
        val messages = json.optJSONArray("messages")
            ?: return openAiError(400, "invalid_request_error", "missing_messages", "messages array is required")
        if (messages.length() == 0) {
            return openAiError(400, "invalid_request_error", "empty_messages", "messages must not be empty")
        }
        val requestedModel = json.optString("model").trim().takeIf(String::isNotEmpty)
        val localOnly = requestedModel.equals("nexo-local", ignoreCase = true) ||
            requestedModel.equals("local", ignoreCase = true)
        val maxTokens = when {
            json.has("max_completion_tokens") && !json.isNull("max_completion_tokens") ->
                json.optInt("max_completion_tokens").takeIf { it > 0 }
            json.has("max_tokens") && !json.isNull("max_tokens") ->
                json.optInt("max_tokens").takeIf { it > 0 }
            else -> null
        }
        val temperature = if (json.has("temperature") && !json.isNull("temperature")) {
            json.optDouble("temperature").takeIf { !it.isNaN() && !it.isInfinite() }?.coerceIn(0.0, 2.0)
        } else {
            null
        }
        val topP = if (json.has("top_p") && !json.isNull("top_p")) {
            json.optDouble("top_p").takeIf { !it.isNaN() && !it.isInfinite() }?.coerceIn(0.0, 1.0)
        } else {
            null
        }
        val tools = json.optJSONArray("tools")?.takeIf { it.length() > 0 }
        val toolChoice = if (json.has("tool_choice") && !json.isNull("tool_choice")) {
            json.opt("tool_choice")
        } else {
            null
        }
        val stream = json.optBoolean("stream", false)
        val requireVision = messagesContainsImage(messages)

        return cliResult {
            val result = backend.completeChat(
                CliLlmCompletionRequest(
                    messages = messages,
                    modelId = requestedModel,
                    localOnly = localOnly,
                    maxTokens = maxTokens?.coerceIn(1, 32_768),
                    requireVision = requireVision,
                    temperature = temperature,
                    topP = topP,
                    tools = tools,
                    toolChoice = toolChoice,
                ),
            )
            val id = "chatcmpl-${UUID.randomUUID().toString().replace("-", "").take(24)}"
            val created = clockEpochSeconds()
            val hasToolCalls = result.toolCalls != null && result.toolCalls.length() > 0
            val finishReason = if (hasToolCalls && result.finishReason.equals("stop", ignoreCase = true)) {
                "tool_calls"
            } else {
                normalizeFinishReason(result.finishReason)
            }
            if (stream) {
                val sse = buildString {
                    val deltaObj = JSONObject().put("role", "assistant")
                    if (result.content.isNotEmpty() || !hasToolCalls) {
                        deltaObj.put("content", result.content)
                    }
                    if (hasToolCalls) {
                        deltaObj.put("tool_calls", result.toolCalls)
                    }
                    val deltaChunk = JSONObject()
                        .put("id", id)
                        .put("object", "chat.completion.chunk")
                        .put("created", created)
                        .put("model", result.model)
                        .put(
                            "choices",
                            JSONArray().put(
                                JSONObject()
                                    .put("index", 0)
                                    .put("delta", deltaObj)
                                    .put("finish_reason", JSONObject.NULL),
                            ),
                        )
                    append("data: ").append(deltaChunk).append("\n\n")
                    val doneChunk = JSONObject()
                        .put("id", id)
                        .put("object", "chat.completion.chunk")
                        .put("created", created)
                        .put("model", result.model)
                        .put(
                            "choices",
                            JSONArray().put(
                                JSONObject()
                                    .put("index", 0)
                                    .put("delta", JSONObject())
                                    .put("finish_reason", finishReason),
                            ),
                        )
                    append("data: ").append(doneChunk).append("\n\n")
                    append("data: [DONE]\n\n")
                }
                OpenAiProxyReply(
                    statusCode = 200,
                    contentType = "text/event-stream; charset=utf-8",
                    body = sse,
                )
            } else {
                val messageObj = JSONObject()
                    .put("role", "assistant")
                    .put("content", if (hasToolCalls && result.content.isEmpty()) JSONObject.NULL else result.content)
                if (hasToolCalls) {
                    messageObj.put("tool_calls", result.toolCalls)
                }
                if (result.reasoningContent.isNotBlank()) {
                    messageObj.put("reasoning_content", result.reasoningContent)
                }
                val totalTokens = result.promptTokens + result.completionTokens
                val body = JSONObject()
                    .put("id", id)
                    .put("object", "chat.completion")
                    .put("created", created)
                    .put("model", result.model)
                    .put(
                        "choices",
                        JSONArray().put(
                            JSONObject()
                                .put("index", 0)
                                .put("message", messageObj)
                                .put("finish_reason", finishReason),
                        ),
                    )
                    .put(
                        "usage",
                        JSONObject()
                            .put("prompt_tokens", result.promptTokens)
                            .put("completion_tokens", result.completionTokens)
                            .put("total_tokens", totalTokens),
                    )
                    .toString()
                OpenAiProxyReply(statusCode = 200, body = body)
            }
        }.getOrElse {
            openAiError(502, "api_error", "completion_failed", "Completion failed")
        }
    }

    suspend fun handleEmbeddings(rawBody: String): OpenAiProxyReply {
        val json = cliResult { JSONObject(rawBody) }.getOrNull()
            ?: return openAiError(400, "invalid_request_error", "invalid_json", "Request body must be valid JSON")
        val rawInput = json.opt("input")
            ?: return openAiError(400, "invalid_request_error", "missing_input", "input is required")
        val inputs: List<String> = when (rawInput) {
            is String -> listOf(rawInput)
            is JSONArray -> (0 until rawInput.length()).mapNotNull { i ->
                rawInput.optString(i).takeIf(String::isNotBlank)
            }
            else -> emptyList()
        }.filter(String::isNotBlank)
        if (inputs.isEmpty() || inputs.size > MAX_EMBED_BATCH) {
            return openAiError(
                400,
                "invalid_request_error",
                "invalid_input",
                "input must be a non-empty string or array of up to $MAX_EMBED_BATCH strings",
            )
        }
        val requestedModel = json.optString("model").trim().takeIf(String::isNotEmpty)
        val localOnly = requestedModel.equals("nexo-local", ignoreCase = true) ||
            requestedModel.equals("local", ignoreCase = true)
        val effectiveModelHint = requestedModel?.takeUnless { it.equals("nexo-local", true) || it.equals("local", true) || it.equals("nexo-default", true) }

        return cliResult {
            val data = JSONArray()
            var resolvedModel = requestedModel ?: "nexo-local"
            inputs.forEachIndexed { idx, text ->
                val emb = backend.embed(text, effectiveModelHint, localOnly)
                resolvedModel = emb.model
                val vec = JSONArray().apply { emb.vector.forEach { put(it.toDouble()) } }
                data.put(
                    JSONObject()
                        .put("object", "embedding")
                        .put("index", idx)
                        .put("embedding", vec),
                )
            }
            val body = JSONObject()
                .put("object", "list")
                .put("data", data)
                .put("model", resolvedModel)
                .put("usage", JSONObject().put("prompt_tokens", 0).put("total_tokens", 0))
                .toString()
            OpenAiProxyReply(statusCode = 200, body = body)
        }.getOrElse {
            openAiError(502, "api_error", "embedding_failed", "Embedding failed")
        }
    }

    private fun messagesContainsImage(messages: JSONArray): Boolean {
        for (i in 0 until messages.length()) {
            val content = messages.optJSONObject(i)?.optJSONArray("content") ?: continue
            for (j in 0 until content.length()) {
                val type = content.optJSONObject(j)?.optString("type").orEmpty()
                if (type == "image_url" || type == "input_image") return true
            }
        }
        return false
    }

    private fun normalizeFinishReason(raw: String): String = when (raw.lowercase()) {
        "max_tokens", "length" -> "length"
        "tool_calls", "tool_use" -> "tool_calls"
        else -> "stop"
    }

    companion object {
        private const val MAX_EMBED_BATCH = 32

        fun openAiError(
            statusCode: Int,
            type: String,
            code: String,
            message: String,
            exitCode: Int = 1,
        ): OpenAiProxyReply = OpenAiProxyReply(
            statusCode = statusCode,
            body = JSONObject()
                .put(
                    "error",
                    JSONObject()
                        .put("message", message)
                        .put("type", type)
                        .put("code", code),
                )
                .toString(),
            exitCode = exitCode,
        )
    }
}
