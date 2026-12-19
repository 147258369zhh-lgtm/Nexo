package io.github.mangi.nexo.agent.cli

import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import org.json.JSONArray
import org.json.JSONObject

class LlmCliBridgeHandler(
    private val completer: suspend (CliLlmCompletionRequest) -> CliLlmCompletionResult,
    private val modelLister: suspend (localOnly: Boolean) -> List<CliModelDescriptor>,
) : CliBridgeHandler {
    override val namespace: String = "llm"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("llm", "complete", "Complete a prompt using Nexo's configured cloud or local LLM router", EffectClass.READ),
        CliBridgeCommand("llm", "models", "List available Nexo cloud and local models without exposing credentials", EffectClass.READ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "complete" -> handleComplete(request)
        "models" -> handleModels(request)
        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported llm action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun handleComplete(request: CliBridgeRequest): CliBridgeResponse {
        val directPrompt = (request.args["prompt"] ?: request.positional.joinToString(" ")).trim()
        val stdinText = request.args["stdin"]?.trim().orEmpty()
        val prompt = when {
            directPrompt.isNotEmpty() && stdinText.isNotEmpty() -> "$directPrompt\n\n$stdinText"
            directPrompt.isNotEmpty() -> directPrompt
            else -> stdinText
        }
        if (prompt.isBlank()) {
            return CliBridgeResponse.error(
                "MISSING_PROMPT",
                "Usage: nexo llm complete [--local] [--model <id>] [--system <text>] [--max-tokens <n>] <prompt>",
            )
        }
        val localOnly = request.args["local"].equals("true", ignoreCase = true)
        val modelId = request.args["model"]?.trim()?.takeIf(String::isNotEmpty)
        val systemPrompt = request.args["system"]?.trim()?.takeIf(String::isNotEmpty)
        val maxTokens = (request.args["max-tokens"] ?: request.args["max_tokens"])?.toIntOrNull()?.coerceIn(1, 32_768)
        val messages = JSONArray().apply {
            systemPrompt?.let { put(JSONObject().put("role", "system").put("content", it)) }
            put(AgentConversationCodec.userTextMessage(prompt))
        }
        val req = CliLlmCompletionRequest(messages, modelId, localOnly, maxTokens)
        return cliResult {
            val result = completer(req)
            val payload = JSONObject()
                .put("model", result.model)
                .put("provider_id", result.providerId)
                .put("local", result.isLocal)
                .put("content", result.content)
                .put("finish_reason", result.finishReason)
                .put("usage", JSONObject().put("prompt_tokens", result.promptTokens).put("completion_tokens", result.completionTokens))
            if (result.reasoningContent.isNotBlank()) payload.put("reasoning_content", result.reasoningContent)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("LLM_FAILED", err.message ?: "LLM completion failed")
        }
    }

    private suspend fun handleModels(request: CliBridgeRequest): CliBridgeResponse {
        val localOnly = request.args["local"].equals("true", ignoreCase = true)
        return cliResult {
            val models = modelLister(localOnly)
            val arr = JSONArray().apply {
                models.forEach { m ->
                    put(
                        JSONObject()
                            .put("id", m.id)
                            .put("display_name", m.displayName)
                            .put("provider_id", m.providerId)
                            .put("local", m.isLocal)
                            .put("supports_vision", m.supportsVision)
                            .put("embedding", m.isEmbedding),
                    )
                }
            }
            CliBridgeResponse.ok(JSONObject().put("count", arr.length()).put("models", arr).toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("LLM_MODELS_FAILED", err.message ?: "Failed to list models")
        }
    }
}

class EmbedCliBridgeHandler(
    private val embedder: suspend (text: String, localOnly: Boolean, modelId: String?) -> CliEmbeddingResult,
    private val workspaceFile: ((String) -> File?)? = null,
) : CliBridgeHandler {
    override val namespace: String = "embed"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("embed", "text", "Compute text embedding via Nexo local/cloud embedding runtime", EffectClass.READ),
        CliBridgeCommand("embed", "compute", "Compute text embedding via Nexo local/cloud embedding runtime", EffectClass.READ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        if (request.action !in setOf("text", "compute")) {
            return CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported embed action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
        }
        val filePath = request.args["file"]?.trim()?.takeIf(String::isNotEmpty)
        val inputText = if (filePath != null) {
            val resolve = workspaceFile ?: return CliBridgeResponse.error("EMBED_CONTEXT_UNAVAILABLE", "Context unavailable for --file")
            cliResult {
                val file = resolve(filePath)
                    ?: return CliBridgeResponse.error("FILE_NOT_FOUND", "Workspace file not found: $filePath", CliBridgeResponse.EXIT_NOT_FOUND)
                val bytes = ByteArray(MAX_EMBED_FILE_BYTES + 1)
                var count = 0
                Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                    while (count < bytes.size) {
                        val read = input.read(bytes, count, bytes.size - count)
                        if (read < 0) break
                        check(read > 0) { "Workspace file read stalled" }
                        count += read
                    }
                }
                if (count > MAX_EMBED_FILE_BYTES) {
                    return CliBridgeResponse.error("FILE_TOO_LARGE", "Embedding input file exceeds 128 KiB")
                }
                String(bytes, 0, count, Charsets.UTF_8).take(16_000)
            }.getOrElse {
                return CliBridgeResponse.error("EMBED_FAILED", "Unable to read workspace file")
            }
        } else {
            (request.args["text"] ?: request.positional.joinToString(" ").ifBlank { request.args["stdin"].orEmpty() }).trim()
        }
        if (inputText.isBlank()) {
            return CliBridgeResponse.error("MISSING_TEXT", "Usage: nexo embed [--local] [--file <path>] <text>")
        }
        val localOnly = request.args["local"].equals("true", ignoreCase = true)
        val modelId = request.args["model"]?.trim()?.takeIf(String::isNotEmpty)
        return cliResult {
            val result = embedder(inputText, localOnly, modelId)
            val vecJson = JSONArray().apply { result.vector.forEach { put(it.toDouble()) } }
            val payload = JSONObject()
                .put("model", result.model)
                .put("local", result.isLocal)
                .put("dimensions", result.vector.size)
                .put("vector", vecJson)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("EMBED_FAILED", err.message ?: "Embedding computation failed")
        }
    }

    private companion object {
        const val MAX_EMBED_FILE_BYTES = 128 * 1024
    }
}
