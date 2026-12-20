package io.github.mangi.nexo.agent.cli

import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class CliEmbeddingRouter(
    private val registered: suspend (String) -> CliEmbeddingResult?,
    private val installed: suspend (String, String?) -> CliEmbeddingResult?,
    private val cloud: suspend (String, String?) -> CliEmbeddingResult,
) {
    suspend fun embed(text: String, localOnly: Boolean, modelId: String?): CliEmbeddingResult = withContext(Dispatchers.IO) {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "Embedding text must not be empty" }
        if (modelId.isNullOrBlank()) registered(trimmed)?.let { return@withContext it }
        installed(trimmed, modelId)?.let { return@withContext it }
        if (localOnly) error("未找到可用的本地向量模型（LiteRT-LM Embedding）")
        cloud(trimmed, modelId)
    }
}

/** The document tool publishes the response as bytes before returning its status. */
suspend fun cliCloudEmbedding(
    trimmed: String,
    modelId: String?,
    configured: Boolean,
    defaultModel: String,
    execute: suspend (args: JSONObject, saveOutput: suspend (String, String, ByteArray) -> JSONObject) -> JSONObject,
): CliEmbeddingResult {
    if (!configured) error("未安装本地向量模型且未配置云端百炼 Embedding 凭据")
    var capturedVector: FloatArray? = null
    var capturedModel = modelId?.takeIf(String::isNotBlank) ?: defaultModel
    val args = JSONObject()
        .put("operation", "embedding")
        .put("texts", JSONArray().put(trimmed))
        .put("request_id", "cli-emb-${UUID.randomUUID().toString().take(12)}")
    if (!modelId.isNullOrBlank()) args.put("model", modelId)
    val result = execute(args) { _, _, bytes ->
        runCatching {
            val parsed = JSONObject(bytes.toString(Charsets.UTF_8))
            val arr = parsed.optJSONArray("data")?.optJSONObject(0)?.optJSONArray("embedding")
            if (arr != null && arr.length() > 0) {
                capturedVector = FloatArray(arr.length()) { i -> arr.getDouble(i).toFloat() }
            }
            parsed.optString("model").takeIf(String::isNotBlank)?.let { capturedModel = it }
        }
        JSONObject().put("ok", true)
    }
    if (!result.optBoolean("ok", false)) {
        error(result.optString("error").ifBlank { "云端向量化调用失败" })
    }
    val vec = capturedVector ?: error("云端向量响应为空")
    return CliEmbeddingResult(model = capturedModel, vector = vec, isLocal = false)
}
