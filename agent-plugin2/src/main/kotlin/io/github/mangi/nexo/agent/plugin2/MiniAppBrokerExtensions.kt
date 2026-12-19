package io.github.mangi.nexo.agent.plugin2

import android.util.Base64
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class MiniAppEmbeddingOutput(
    val vector: FloatArray,
    val modelId: String,
    val backend: String = "local",
)

fun interface MiniAppEmbeddingInvoker {
    suspend fun embed(text: String): MiniAppEmbeddingOutput
}

data class MiniAppAsrOutput(
    val text: String,
    val provider: String,
    val durationMs: Long = 0L,
)

fun interface MiniAppAsrInvoker {
    suspend fun transcribe(audioBytes: ByteArray, language: String?): MiniAppAsrOutput
}

data class MiniAppTtsOutput(
    val wavBytes: ByteArray,
    val provider: String,
    val sampleRateHz: Int = 24_000,
)

fun interface MiniAppTtsInvoker {
    suspend fun synthesize(text: String, voice: String?, language: String?, speed: Float?): MiniAppTtsOutput
}

fun interface MiniAppBusRegistryProvider {
    suspend fun registrations(): List<UnifiedCapabilityRegistration>
}

fun interface MiniAppBusToolExecutor {
    suspend fun execute(
        registration: UnifiedCapabilityRegistration,
        toolId: String,
        args: JSONObject,
    ): JSONObject
}

/**
 * Brokered Live Space host superpowers (`models.embed`, `speech.asr`, `speech.tts`, `bus.call`).
 * All callers MUST already have passed [MiniAppPermissionStore] grant verification and unified
 * [io.github.zhh_lgtm.nexo.approval.PolicyEngine] + Option B 4 Hard Red Lines enforcement in
 * the MiniApp capability broker. Raw model/speech/connector credentials are NEVER exposed to plugins.
 */
class MiniAppBrokerExtensions(
    private val store: Plugin2Store,
    private val permissions: MiniAppPermissionStore,
    private val workspaceTools: MiniAppWorkspaceTools,
    private val embeddingInvoker: MiniAppEmbeddingInvoker,
    private val asrInvoker: MiniAppAsrInvoker,
    private val ttsInvoker: MiniAppTtsInvoker,
    private val busRegistryProvider: MiniAppBusRegistryProvider,
    private val busToolExecutor: MiniAppBusToolExecutor,
) {

    suspend fun execute(
        record: Plugin2Record,
        method: String,
        params: JSONObject,
        checkCurrent: suspend () -> Unit,
        pluginToolFallback: suspend (Plugin2Record, JSONObject) -> JSONObject,
    ): JSONObject = when (method) {
        "models.embed" -> executeModelsEmbed(params, checkCurrent)
        "speech.asr" -> executeSpeechAsr(record, params, checkCurrent)
        "speech.tts" -> executeSpeechTts(record, params, checkCurrent)
        "bus.call" -> executeBusCall(record, params, checkCurrent, pluginToolFallback)
        else -> throw Plugin2InvocationDenied("不支持的扩展能力方法：$method", "PLUGIN2_BROKER_METHOD_UNSUPPORTED")
    }

    private suspend fun executeModelsEmbed(params: JSONObject, checkCurrent: suspend () -> Unit): JSONObject = withContext(Dispatchers.IO) {
        val batch = params.optJSONArray("texts")
        if (batch != null) {
            require(batch.length() in 1..MAX_EMBED_BATCH) { "texts 数量须在 1..$MAX_EMBED_BATCH 之间" }
            val inputs = (0 until batch.length()).map { idx ->
                batch.optString(idx).trim().also {
                    require(it.isNotEmpty() && it.length <= MAX_EMBED_CHARS) { "texts[$idx] 长度无效" }
                }
            }
            require(inputs.sumOf { it.length } <= MAX_EMBED_TOTAL_CHARS) { "批量文本总长度超过上限" }
            val vectors = JSONArray()
            var modelId = ""
            var backend = ""
            var dim = 0
            for (input in inputs) {
                checkCurrent()
                val out = embeddingInvoker.embed(input)
                modelId = out.modelId
                backend = out.backend
                dim = out.vector.size
                vectors.put(floatArrayToJson(out.vector))
            }
            return@withContext JSONObject()
                .put("ok", true)
                .put("model", modelId)
                .put("backend", backend)
                .put("dimensions", dim)
                .put("embeddings", vectors)
        }
        val text = params.optString("text").ifBlank { params.optString("input") }.trim()
        require(text.isNotEmpty() && text.length <= MAX_EMBED_CHARS) { "向量文本长度须在 1..$MAX_EMBED_CHARS 之间" }
        checkCurrent()
        val out = embeddingInvoker.embed(text)
        JSONObject()
            .put("ok", true)
            .put("model", out.modelId)
            .put("backend", out.backend)
            .put("dimensions", out.vector.size)
            .put("embedding", floatArrayToJson(out.vector))
    }

    private suspend fun executeSpeechAsr(
        record: Plugin2Record,
        params: JSONObject,
        checkCurrent: suspend () -> Unit,
    ): JSONObject = withContext(Dispatchers.IO) {
        val (audioBytes, workspaceVersion) = resolveInputAudioBytes(record, params)
        require(audioBytes.isNotEmpty() && audioBytes.size <= MAX_AUDIO_BYTES) {
            "音频大小须在 1B..${MAX_AUDIO_BYTES / (1024 * 1024)}MB 之间"
        }
        val language = params.optString("language").trim().take(32).takeIf(String::isNotEmpty)
        val started = System.currentTimeMillis()
        checkCurrent()
        if (workspaceVersion != null && requireWorkspacePermission(record) != workspaceVersion) {
            throw Plugin2InvocationDenied("应用权限已变化，请重新发起请求", "PLUGIN2_GRANT_CHANGED")
        }
        val out = asrInvoker.transcribe(audioBytes, language)
        val elapsed = out.durationMs.takeIf { it > 0L } ?: (System.currentTimeMillis() - started).coerceAtLeast(0L)
        JSONObject()
            .put("ok", true)
            .put("text", out.text)
            .put("provider", out.provider)
            .put("durationMs", elapsed)
    }

    private suspend fun executeSpeechTts(
        record: Plugin2Record,
        params: JSONObject,
        checkCurrent: suspend () -> Unit,
    ): JSONObject = withContext(Dispatchers.IO) {
        val text = params.optString("text").trim()
        require(text.isNotEmpty() && text.length <= MAX_TTS_CHARS) { "合成文本须在 1..$MAX_TTS_CHARS 字之间" }
        val voice = params.optString("voice").trim().take(120).takeIf(String::isNotEmpty)
        val language = params.optString("language").trim().take(32).takeIf(String::isNotEmpty)
        val speed = if (params.has("speed") && !params.isNull("speed")) {
            params.getDouble("speed").toFloat().coerceIn(0.5f, 2.0f)
        } else null
        val workspacePathRaw = params.optString("workspacePath").trim()
        val output = if (workspacePathRaw.isEmpty()) null else {
            val version = requireWorkspacePermission(record)
            val (target, guestPath) = workspaceTools.resolveConfinedPath(workspacePathRaw, allowRoot = false)
            Triple(version, target, guestPath)
        }
        checkCurrent()
        val out = ttsInvoker.synthesize(text, voice, language, speed)
        checkCurrent()
        require(out.wavBytes.isNotEmpty() && out.wavBytes.size <= MAX_AUDIO_BYTES) { "合成音频结果大小异常" }

        val response = JSONObject()
            .put("ok", true)
            .put("mimeType", "audio/wav")
            .put("bytes", out.wavBytes.size)
            .put("sampleRateHz", out.sampleRateHz)
            .put("provider", out.provider)

        if (output != null) {
            val (version, target, guestPath) = output
            if (requireWorkspacePermission(record) != version) {
                throw Plugin2InvocationDenied("应用权限已变化，请重新发起请求", "PLUGIN2_GRANT_CHANGED")
            }
            workspaceTools.writeConfined(target, out.wavBytes, MAX_AUDIO_BYTES)
            response.put("workspacePath", guestPath)
        } else {
            val defaultName = "tts-${System.currentTimeMillis()}.wav"
            val requestedUri = params.optString("outputUri").trim()
                .ifBlank {
                    val safeName = params.optString("fileName").trim()
                        .substringAfterLast('/').substringAfterLast('\\')
                        .replace(Regex("[^A-Za-z0-9._-]"), "_")
                        .ifBlank { defaultName }
                        .let { if (it.endsWith(".wav", ignoreCase = true)) it else "$it.wav" }
                    "data://speech/$safeName"
                }
            val file = store.resolveDataUri(record.id, requestedUri)
            file.parentFile?.mkdirs()
            file.writeBytes(out.wavBytes)
            response.put("uri", requestedUri)
        }
        if (params.optBoolean("returnBase64", false) && out.wavBytes.size <= MAX_INLINE_AUDIO_BYTES) {
            response.put("audioBase64", Base64.encodeToString(out.wavBytes, Base64.NO_WRAP))
        }
        response
    }

    private suspend fun executeBusCall(
        record: Plugin2Record,
        params: JSONObject,
        checkCurrent: suspend () -> Unit,
        pluginToolFallback: suspend (Plugin2Record, JSONObject) -> JSONObject,
    ): JSONObject = withContext(Dispatchers.IO) {
        val target = params.optString("target").ifBlank { params.optString("tool") }.trim()
        if (target.isEmpty()) {
            throw Plugin2InvocationDenied("bus.call 缺少目标工具名 target", "PLUGIN2_BUS_TARGET_REQUIRED")
        }
        if (MiniAppMethodPolicy.isForbiddenHostMethod(target)) {
            throw Plugin2InvocationDenied("禁止通过能力总线调用宿主特权能力：$target", "PLUGIN2_HOST_PRIVILEGE_DENIED")
        }
        val requestedRegId = params.optString("registrationId").trim()
        val registrations = busRegistryProvider.registrations()
        val matched = registrations.firstOrNull { reg ->
            val idMatches = requestedRegId.isEmpty() || reg.registrationId == requestedRegId
            val toolMatches = target in reg.toolIds || (reg.registrationId == target && reg.toolIds.size == 1)
            idMatches && toolMatches
        } ?: throw Plugin2InvocationDenied(
            "目标工具未在统一能力总线注册：$target",
            "PLUGIN2_BUS_TARGET_UNREGISTERED",
        )
        if (!matched.readyForDispatch) {
            throw Plugin2InvocationDenied(
                "目标能力未启用或未完成授权：${matched.registrationId} (${matched.healthStatus})",
                "PLUGIN2_BUS_TARGET_UNAPPROVED",
            )
        }
        val resolvedToolId = if (target in matched.toolIds) target else matched.toolIds.first()
        // Registration aliases must obey the same host boundary as direct tool names.
        if (MiniAppMethodPolicy.isForbiddenHostMethod(resolvedToolId)) {
            throw Plugin2InvocationDenied("禁止通过能力总线调用宿主特权能力：$resolvedToolId", "PLUGIN2_HOST_PRIVILEGE_DENIED")
        }
        checkCurrent()
        val args = params.optJSONObject("args") ?: JSONObject()

        if (matched.kind in PERSONAL_ONLY_BUS_KINDS && record.trustTier != PluginTrustTier.PERSONAL_TRUSTED) {
            throw Plugin2InvocationDenied(
                "第三方插件禁止通过能力总线调用 ${matched.kind.wireValue} 连接器",
                "PLUGIN2_BUS_KIND_UNSUPPORTED",
            )
        }

        if (matched.kind == CapabilityBusKind.PLUGIN2) {
            val adapted = JSONObject()
                .put("name", resolvedToolId)
                .put("args", args)
                .apply {
                    val providerId = params.optString("providerId").trim()
                        .ifBlank { matched.metadata["plugin_id"].orEmpty() }
                    val providerVersion = params.optString("providerVersion").trim()
                        .ifBlank { matched.metadata["version"].orEmpty() }
                    if (providerId.isNotEmpty()) put("providerId", providerId)
                    if (providerVersion.isNotEmpty()) put("providerVersion", providerVersion)
                    if (params.has("contractVersion")) put("contractVersion", params.optInt("contractVersion", 1))
                }
            val result = pluginToolFallback(record, adapted)
            return@withContext JSONObject()
                .put("ok", true)
                .put("registrationId", matched.registrationId)
                .put("kind", matched.kind.wireValue)
                .put("tool", resolvedToolId)
                .put("result", result.opt("result") ?: result)
        }

        val out = busToolExecutor.execute(matched, resolvedToolId, args)
        JSONObject()
            .put("ok", true)
            .put("registrationId", matched.registrationId)
            .put("kind", matched.kind.wireValue)
            .put("tool", resolvedToolId)
            .put("result", out)
    }

    private fun resolveInputAudioBytes(record: Plugin2Record, params: JSONObject): Pair<ByteArray, Long?> {
        val uri = params.optString("uri").trim()
        if (uri.isNotEmpty()) {
            val file = store.resolveDataUri(record.id, uri)
            if (!file.isFile || !file.canRead()) {
                throw Plugin2InvocationDenied("插件音频文件不存在或不可读：$uri", "PLUGIN2_AUDIO_NOT_FOUND")
            }
            val bytes = file.inputStream().use { it.readNBytes(MAX_AUDIO_BYTES + 1) }
            if (bytes.size > MAX_AUDIO_BYTES) {
                throw Plugin2InvocationDenied("音频文件超过大小上限", "PLUGIN2_AUDIO_TOO_LARGE")
            }
            return bytes to null
        }
        val workspacePath = params.optString("workspacePath").trim()
        if (workspacePath.isNotEmpty()) {
            val version = requireWorkspacePermission(record)
            val (file, guestPath) = workspaceTools.resolveConfinedPath(workspacePath, allowRoot = false)
            if (!file.isFile || !file.canRead()) {
                throw Plugin2InvocationDenied("工作区音频文件不存在：$guestPath", "PLUGIN2_AUDIO_NOT_FOUND")
            }
            return try {
                workspaceTools.readBounded(file, MAX_AUDIO_BYTES, guestPath) to version
            } catch (e: Plugin2InvocationDenied) {
                if (e.code != "PLUGIN2_WORKSPACE_FILE_TOO_LARGE") throw e
                throw Plugin2InvocationDenied("音频文件超过大小上限", "PLUGIN2_AUDIO_TOO_LARGE")
            }
        }
        val base64 = params.optString("audioBase64").trim()
        if (base64.isNotEmpty()) {
            if (base64.length > (MAX_AUDIO_BYTES * 4L / 3L) + 16) {
                throw Plugin2InvocationDenied("音频 Base64 超过大小上限", "PLUGIN2_AUDIO_TOO_LARGE")
            }
            return Base64.decode(base64, Base64.DEFAULT) to null
        }
        throw Plugin2InvocationDenied("speech.asr 需要提供 uri / workspacePath / audioBase64", "PLUGIN2_AUDIO_REQUIRED")
    }

    private fun requireWorkspacePermission(record: Plugin2Record): Long =
        permissions.grantedVersion(record, MiniAppPermissions.WORKSPACE_TOOLS)
            ?: throw Plugin2InvocationDenied(
                "读写 /workspace 音频需要授予 workspace.tools 权限",
                "PLUGIN2_PERMISSION_NOT_GRANTED",
            )

    private fun floatArrayToJson(vector: FloatArray): JSONArray = JSONArray().apply {
        vector.forEach { put(it.toDouble()) }
    }

    companion object {
        val METHODS: Set<String> = setOf("models.embed", "speech.asr", "speech.tts", "bus.call")
        private val PERSONAL_ONLY_BUS_KINDS: Set<CapabilityBusKind> = setOf(
            CapabilityBusKind.MAIL,
            CapabilityBusKind.CLOUD_DRIVE,
            CapabilityBusKind.GENERIC_CONNECTOR,
        )
        private const val MAX_EMBED_CHARS = 16_000
        private const val MAX_EMBED_BATCH = 32
        private const val MAX_EMBED_TOTAL_CHARS = 48_000
        private const val MAX_TTS_CHARS = 4_000
        private const val MAX_AUDIO_BYTES = 16 * 1024 * 1024
        private const val MAX_INLINE_AUDIO_BYTES = 2 * 1024 * 1024
    }
}
