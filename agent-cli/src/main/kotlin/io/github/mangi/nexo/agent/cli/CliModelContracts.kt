package io.github.mangi.nexo.agent.cli

import org.json.JSONArray

data class CliLlmCompletionRequest(
    val messages: JSONArray,
    val modelId: String? = null,
    val localOnly: Boolean = false,
    val maxTokens: Int? = null,
    val requireVision: Boolean = false,
    val temperature: Double? = null,
    val topP: Double? = null,
    val tools: JSONArray? = null,
    val toolChoice: Any? = null,
)

data class CliLlmCompletionResult(
    val model: String,
    val providerId: String,
    val isLocal: Boolean,
    val content: String,
    val reasoningContent: String = "",
    val finishReason: String = "stop",
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val toolCalls: JSONArray? = null,
)

data class CliEmbeddingResult(
    val model: String,
    val vector: FloatArray,
    val isLocal: Boolean,
)

data class CliModelDescriptor(
    val id: String,
    val displayName: String,
    val providerId: String,
    val isLocal: Boolean,
    val supportsVision: Boolean = false,
    val isEmbedding: Boolean = false,
)
