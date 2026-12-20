package io.github.mangi.nexo.agent.cli

import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Local-only selection never asks the configured provider catalog for a fallback. */
class CliModelRouter<C : Any>(
    private val initialize: () -> Unit,
    private val localModels: () -> List<CliModelDescriptor>,
    private val configuredModels: suspend () -> List<CliModelDescriptor>,
    private val local: (String?, Boolean) -> C?,
    private val configured: suspend (String) -> C?,
    private val primary: suspend () -> C?,
    private val vision: suspend () -> C?,
    private val supportsVision: (C) -> Boolean,
) {
    suspend fun listModels(localOnly: Boolean): List<CliModelDescriptor> = withContext(Dispatchers.IO) {
        cliResult { initialize() }
        val installed = localModels()
        val all = if (localOnly) installed else installed + configuredModels()
        all.distinctBy { it.id }
    }

    suspend fun complete(
        req: CliLlmCompletionRequest,
        send: suspend (C, CliLlmCompletionRequest) -> CliLlmCompletionResult,
    ): CliLlmCompletionResult = withContext(Dispatchers.IO) {
        val config = resolveConfig(req.modelId, req.localOnly, req.requireVision)
            ?: error(
                if (req.localOnly) "未找到可用的本地离线文本模型，请先在本地模型页安装并启用"
                else "未配置可用模型，请先在设置中配置云端或本地模型",
            )
        send(config, req)
    }

    private suspend fun resolveConfig(requestedModel: String?, localOnly: Boolean, requireVision: Boolean): C? {
        cliResult { initialize() }
        val normalized = requestedModel?.trim()?.takeIf(String::isNotEmpty)
        val forceLocal = localOnly || normalized.equals("local", ignoreCase = true) ||
            normalized.equals("nexo-local", ignoreCase = true)
        if (forceLocal) {
            val targetId = normalized?.takeUnless { it.equals("local", true) || it.equals("nexo-local", true) }
            return local(targetId, requireVision)
        }
        if (normalized != null && !normalized.equals("nexo-default", ignoreCase = true)) {
            local(normalized, requireVision)?.let { return it }
            configured(normalized)?.let { if (!requireVision || supportsVision(it)) return it }
        }
        val fallback = primary()
        if (fallback != null && (!requireVision || supportsVision(fallback))) return fallback
        if (requireVision) {
            vision()?.let { return it }
            local(null, true)?.let { return it }
        }
        return fallback ?: local(null, requireVision)
    }
}

fun cliCompletionResult(
    model: String,
    providerId: String,
    local: Boolean,
    msg: JSONObject,
    stopReason: String,
    inputTokens: Int?,
    outputTokens: Int?,
): CliLlmCompletionResult = CliLlmCompletionResult(
    model = model,
    providerId = providerId,
    isLocal = local,
    content = extractTextContent(msg.opt("content")),
    reasoningContent = msg.optString("reasoning_content").orEmpty(),
    finishReason = stopReason.lowercase(Locale.ROOT),
    promptTokens = inputTokens ?: 0,
    completionTokens = outputTokens ?: 0,
    toolCalls = msg.optJSONArray("tool_calls")?.takeIf { it.length() > 0 },
)

private fun extractTextContent(raw: Any?): String = when (raw) {
    is String -> raw
    is JSONArray -> buildString {
        for (i in 0 until raw.length()) {
            val part = raw.optJSONObject(i) ?: continue
            if (part.optString("type") == "text") append(part.optString("text"))
        }
    }
    else -> ""
}
