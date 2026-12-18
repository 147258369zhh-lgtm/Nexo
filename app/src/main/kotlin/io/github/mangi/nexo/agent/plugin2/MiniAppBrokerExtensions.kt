package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import android.util.Base64
import io.github.mangi.nexo.agent.capability.ApiConnectorSnapshot
import io.github.mangi.nexo.agent.capability.ApiToolExecutor
import io.github.mangi.nexo.agent.capability.UnifiedCapabilityBusRegistry
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.ConnectorTool
import io.github.mangi.nexo.agent.connector.MailCapabilityBusAdapter
import io.github.mangi.nexo.agent.mcp.McpServerManager
import io.github.mangi.nexo.agent.memory.LocalEmbeddingMemoryProvider
import io.github.mangi.nexo.agent.memory.MemoryEmbeddingRegistry
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.LocalEmbeddingRuntime
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntime
import io.github.mangi.nexo.agent.voice.SpeechCredentialPolicy
import io.github.zhh_lgtm.nexo.voice.pcmToWav
import io.github.mangi.nexo.agent.voice.recognizeSpeechFile
import io.github.mangi.nexo.agent.voice.synthesizeSpeech
import io.github.mangi.nexo.agent.voice.validateSpeechSettings
import io.github.mangi.nexo.data.model.AsrProvider
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class MiniAppEmbeddingOutput(
    val vector: FloatArray,
    val modelId: String,
    val backend: String = "local",
)

internal fun interface MiniAppEmbeddingInvoker {
    suspend fun embed(text: String): MiniAppEmbeddingOutput
}

internal data class MiniAppAsrOutput(
    val text: String,
    val provider: String,
    val durationMs: Long = 0L,
)

internal fun interface MiniAppAsrInvoker {
    suspend fun transcribe(audioBytes: ByteArray, language: String?): MiniAppAsrOutput
}

internal data class MiniAppTtsOutput(
    val wavBytes: ByteArray,
    val provider: String,
    val sampleRateHz: Int = 24_000,
)

internal fun interface MiniAppTtsInvoker {
    suspend fun synthesize(text: String, voice: String?, language: String?, speed: Float?): MiniAppTtsOutput
}

internal fun interface MiniAppBusRegistryProvider {
    suspend fun registrations(): List<UnifiedCapabilityRegistration>
}

internal fun interface MiniAppBusToolExecutor {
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
 * [MiniAppCapabilityBroker]. Raw model/speech/connector credentials are NEVER exposed to plugins.
 */
internal class MiniAppBrokerExtensions(
    private val appContext: Context,
    private val store: Plugin2Store,
    private val permissions: MiniAppPermissionStore,
    private val workspaceTools: MiniAppWorkspaceTools,
    private val embeddingInvoker: MiniAppEmbeddingInvoker = defaultEmbeddingInvoker(appContext),
    private val asrInvoker: MiniAppAsrInvoker = defaultAsrInvoker(appContext),
    private val ttsInvoker: MiniAppTtsInvoker = defaultTtsInvoker(appContext),
    private val busRegistryProvider: MiniAppBusRegistryProvider = MiniAppBusRegistryProvider {
        UnifiedCapabilityBusRegistry.registrationsSuspend(appContext)
    },
    private val busToolExecutor: MiniAppBusToolExecutor = defaultBusToolExecutor(appContext),
) {

    suspend fun execute(
        record: Plugin2Record,
        method: String,
        params: JSONObject,
        pluginToolFallback: suspend (Plugin2Record, JSONObject) -> JSONObject,
    ): JSONObject = when (method) {
        "models.embed" -> executeModelsEmbed(params)
        "speech.asr" -> executeSpeechAsr(record, params)
        "speech.tts" -> executeSpeechTts(record, params)
        "bus.call" -> executeBusCall(record, params, pluginToolFallback)
        else -> throw Plugin2InvocationDenied("不支持的扩展能力方法：$method", "PLUGIN2_BROKER_METHOD_UNSUPPORTED")
    }

    private suspend fun executeModelsEmbed(params: JSONObject): JSONObject = withContext(Dispatchers.IO) {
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
        val out = embeddingInvoker.embed(text)
        JSONObject()
            .put("ok", true)
            .put("model", out.modelId)
            .put("backend", out.backend)
            .put("dimensions", out.vector.size)
            .put("embedding", floatArrayToJson(out.vector))
    }

    private suspend fun executeSpeechAsr(record: Plugin2Record, params: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val audioBytes = resolveInputAudioBytes(record, params)
        require(audioBytes.isNotEmpty() && audioBytes.size <= MAX_AUDIO_BYTES) {
            "音频大小须在 1B..${MAX_AUDIO_BYTES / (1024 * 1024)}MB 之间"
        }
        val language = params.optString("language").trim().take(32).takeIf(String::isNotEmpty)
        val started = System.currentTimeMillis()
        val out = asrInvoker.transcribe(audioBytes, language)
        val elapsed = out.durationMs.takeIf { it > 0L } ?: (System.currentTimeMillis() - started).coerceAtLeast(0L)
        JSONObject()
            .put("ok", true)
            .put("text", out.text)
            .put("provider", out.provider)
            .put("durationMs", elapsed)
    }

    private suspend fun executeSpeechTts(record: Plugin2Record, params: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val text = params.optString("text").trim()
        require(text.isNotEmpty() && text.length <= MAX_TTS_CHARS) { "合成文本须在 1..$MAX_TTS_CHARS 字之间" }
        val voice = params.optString("voice").trim().take(120).takeIf(String::isNotEmpty)
        val language = params.optString("language").trim().take(32).takeIf(String::isNotEmpty)
        val speed = if (params.has("speed") && !params.isNull("speed")) {
            params.getDouble("speed").toFloat().coerceIn(0.5f, 2.0f)
        } else null
        val out = ttsInvoker.synthesize(text, voice, language, speed)
        require(out.wavBytes.isNotEmpty() && out.wavBytes.size <= MAX_AUDIO_BYTES) { "合成音频结果大小异常" }

        val workspacePathRaw = params.optString("workspacePath").trim()
        val response = JSONObject()
            .put("ok", true)
            .put("mimeType", "audio/wav")
            .put("bytes", out.wavBytes.size)
            .put("sampleRateHz", out.sampleRateHz)
            .put("provider", out.provider)

        if (workspacePathRaw.isNotEmpty()) {
            requireWorkspacePermission(record)
            val (target, guestPath) = workspaceTools.resolveConfinedPath(workspacePathRaw, allowRoot = false)
            target.parentFile?.mkdirs()
            target.writeBytes(out.wavBytes)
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
        pluginToolFallback: suspend (Plugin2Record, JSONObject) -> JSONObject,
    ): JSONObject = withContext(Dispatchers.IO) {
        val target = params.optString("target").ifBlank { params.optString("tool") }.trim()
        if (target.isEmpty()) {
            throw Plugin2InvocationDenied("bus.call 缺少目标工具名 target", "PLUGIN2_BUS_TARGET_REQUIRED")
        }
        if (MiniAppPolicyAdapter.isForbiddenHostMethod(target)) {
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

    private fun resolveInputAudioBytes(record: Plugin2Record, params: JSONObject): ByteArray {
        val uri = params.optString("uri").trim()
        if (uri.isNotEmpty()) {
            val file = store.resolveDataUri(record.id, uri)
            if (!file.isFile || !file.canRead()) {
                throw Plugin2InvocationDenied("插件音频文件不存在或不可读：$uri", "PLUGIN2_AUDIO_NOT_FOUND")
            }
            if (file.length() > MAX_AUDIO_BYTES) {
                throw Plugin2InvocationDenied("音频文件超过大小上限", "PLUGIN2_AUDIO_TOO_LARGE")
            }
            return file.readBytes()
        }
        val workspacePath = params.optString("workspacePath").trim()
        if (workspacePath.isNotEmpty()) {
            requireWorkspacePermission(record)
            val (file, guestPath) = workspaceTools.resolveConfinedPath(workspacePath, allowRoot = false)
            if (!file.isFile || !file.canRead()) {
                throw Plugin2InvocationDenied("工作区音频文件不存在：$guestPath", "PLUGIN2_AUDIO_NOT_FOUND")
            }
            if (file.length() > MAX_AUDIO_BYTES) {
                throw Plugin2InvocationDenied("音频文件超过大小上限", "PLUGIN2_AUDIO_TOO_LARGE")
            }
            return file.readBytes()
        }
        val base64 = params.optString("audioBase64").trim()
        if (base64.isNotEmpty()) {
            if (base64.length > (MAX_AUDIO_BYTES * 4L / 3L) + 16) {
                throw Plugin2InvocationDenied("音频 Base64 超过大小上限", "PLUGIN2_AUDIO_TOO_LARGE")
            }
            return Base64.decode(base64, Base64.DEFAULT)
        }
        throw Plugin2InvocationDenied("speech.asr 需要提供 uri / workspacePath / audioBase64", "PLUGIN2_AUDIO_REQUIRED")
    }

    private fun requireWorkspacePermission(record: Plugin2Record) {
        if (!permissions.isGranted(record, MiniAppPermissions.WORKSPACE_TOOLS)) {
            throw Plugin2InvocationDenied(
                "读写 /workspace 音频需要授予 workspace.tools 权限",
                "PLUGIN2_PERMISSION_NOT_GRANTED",
            )
        }
    }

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
        private const val TTS_SAMPLE_RATE = 24_000

        internal fun defaultEmbeddingInvoker(appContext: Context): MiniAppEmbeddingInvoker = MiniAppEmbeddingInvoker { text ->
            val provider = MemoryEmbeddingRegistry.provider
            if (provider != null && runCatching { provider.isReady() }.getOrDefault(false)) {
                val vec = provider.embed(text)
                if (vec != null && vec.isNotEmpty()) {
                    return@MiniAppEmbeddingInvoker MiniAppEmbeddingOutput(vec, provider.modelId, "registry")
                }
            }
            val record = LocalEmbeddingMemoryProvider.resolveInstalledEmbeddingRecord(appContext)
                ?: throw Plugin2InvocationDenied("宿主尚未配置可用向量模型", "PLUGIN2_EMBEDDING_UNAVAILABLE")
            val res = LocalEmbeddingRuntime.embed(appContext, record, text)
            MiniAppEmbeddingOutput(res.vector, "local:${record.id}", res.backend)
        }

        internal fun defaultAsrInvoker(appContext: Context): MiniAppAsrInvoker = MiniAppAsrInvoker { audioBytes, language ->
            val base = SpeechSettingsRepository.settings()
            val effective = if (language != null) base.copy(language = language) else base
            val started = System.currentTimeMillis()
            if (effective.asr == AsrProvider.LOCAL || LocalSpeechRuntime.isLocalAsrReady(effective)) {
                val pcm16 = extractPcm16FromWavOrRaw(audioBytes)
                val text = LocalSpeechRuntime.transcribe(effective, pcm16)
                return@MiniAppAsrInvoker MiniAppAsrOutput(
                    text = text,
                    provider = "local",
                    durationMs = (System.currentTimeMillis() - started).coerceAtLeast(0L),
                )
            }
            if (RuntimeInvocationScope.controller?.isOnDeviceOnly == true) {
                throw Plugin2InvocationDenied("当前仅限本机模式，已阻止云端语音识别", "PLUGIN2_ON_DEVICE_ONLY")
            }
            val credentials = SpeechCredentialPolicy.resolve(
                appContext,
                effective,
                SpeechSettingsRepository.credentials(appContext),
                synthesis = false,
            )
            val wav = if (isWavContainer(audioBytes)) audioBytes else pcmToWav(audioBytes)
            val text = recognizeSpeechFile(appContext, effective, credentials, wav) {}
            MiniAppAsrOutput(
                text = text,
                provider = effective.asr.name.lowercase(Locale.ROOT),
                durationMs = (System.currentTimeMillis() - started).coerceAtLeast(0L),
            )
        }

        internal fun defaultTtsInvoker(appContext: Context): MiniAppTtsInvoker = MiniAppTtsInvoker { text, voice, language, speed ->
            val base = SpeechSettingsRepository.settings()
            if (base.tts == TtsProvider.NONE) {
                throw Plugin2InvocationDenied("宿主尚未配置语音合成服务", "PLUGIN2_TTS_UNAVAILABLE")
            }
            if (base.tts != TtsProvider.LOCAL && RuntimeInvocationScope.controller?.isOnDeviceOnly == true) {
                throw Plugin2InvocationDenied("当前仅限本机模式，已阻止云端语音合成", "PLUGIN2_ON_DEVICE_ONLY")
            }
            val effective = base.copy(
                language = language ?: base.language,
                localTtsVoiceId = voice ?: base.localTtsVoiceId,
                localTtsLocale = language ?: base.localTtsLocale,
                localTtsRate = speed ?: base.localTtsRate,
            )
            val credentials = SpeechCredentialPolicy.resolve(
                appContext,
                effective,
                SpeechSettingsRepository.credentials(appContext),
                synthesis = true,
            )
            validateSpeechSettings(effective, credentials, synthesis = true)
            val pcm = ByteArrayOutputStream()
            synthesizeSpeech(effective, credentials, text) { chunk ->
                if (pcm.size() + chunk.size > MAX_AUDIO_BYTES) {
                    throw Plugin2InvocationDenied("合成音频超过安全上限", "PLUGIN2_AUDIO_TOO_LARGE")
                }
                pcm.write(chunk)
            }
            MiniAppTtsOutput(
                wavBytes = pcmToWav(pcm.toByteArray(), TTS_SAMPLE_RATE),
                provider = effective.tts.name.lowercase(Locale.ROOT),
                sampleRateHz = TTS_SAMPLE_RATE,
            )
        }

        internal fun defaultBusToolExecutor(appContext: Context): MiniAppBusToolExecutor =
            MiniAppBusToolExecutor { registration, toolId, args ->
                when (registration.kind) {
                    CapabilityBusKind.MCP_HTTP, CapabilityBusKind.MCP_STDIO -> {
                        val serverId = registration.metadata["server_id"]
                            ?.takeIf(String::isNotBlank)
                            ?: registration.registrationId.removePrefix("mcp:")
                        McpServerManager.callTool(serverId, toolId, args)
                    }
                    CapabilityBusKind.OPENAPI -> {
                        val snapshot = ApiConnectorSnapshot.load(appContext)
                        ApiToolExecutor(appContext, snapshot).use { executor ->
                            if (!executor.contains(toolId)) {
                                throw Plugin2InvocationDenied("OpenAPI 工具未激活：$toolId", "PLUGIN2_BUS_TARGET_UNAPPROVED")
                            }
                            val call = AgentToolProtocol.ToolCall(
                                id = "p2bus-${UUID.randomUUID()}",
                                name = toolId,
                                argumentsJson = args.toString(),
                            )
                            val res = executor.execute(call)
                            runCatching { JSONObject(res.content) }.getOrElse {
                                JSONObject().put("text", res.content)
                            }
                        }
                    }
                    CapabilityBusKind.MAIL -> {
                        val merged = JSONObject(args.toString())
                        if (!merged.has("account_id")) registration.metadata["preset_id"]?.let { merged.put("account_id", it) }
                        val binding = MailCapabilityBusAdapter.binding(appContext)
                        try {
                            val res = binding.executor.execute(
                                AgentToolProtocol.ToolCall("p2bus-${UUID.randomUUID()}", toolId, merged.toString()),
                            )
                            runCatching { JSONObject(res.content) }.getOrElse { JSONObject().put("text", res.content) }
                        } finally {
                            binding.executor.close()
                        }
                    }
                    CapabilityBusKind.CLOUD_DRIVE -> {
                        val merged = JSONObject(args.toString())
                        if (!merged.has("provider")) registration.metadata["provider"]?.let { merged.put("provider", it) }
                        val binding = CloudDriveCapabilityBusAdapter.binding(appContext)
                        try {
                            val res = binding.executor.execute(
                                AgentToolProtocol.ToolCall("p2bus-${UUID.randomUUID()}", toolId, merged.toString()),
                            )
                            runCatching { JSONObject(res.content) }.getOrElse { JSONObject().put("text", res.content) }
                        } finally {
                            binding.executor.close()
                        }
                    }
                    CapabilityBusKind.GENERIC_CONNECTOR -> {
                        val connId = registration.metadata["connector_id"]
                            ?.takeIf(String::isNotBlank)
                            ?: registration.registrationId.removePrefix("connector:")
                        ConnectorTool.execute(
                            appContext,
                            JSONObject()
                                .put("connection_id", connId)
                                .put("action", "invoke")
                                .put("capability", toolId)
                                .put("arguments", args),
                        )
                    }
                    else -> throw Plugin2InvocationDenied(
                        "暂不支持插件直接调用该能力类型：${registration.kind.wireValue}",
                        "PLUGIN2_BUS_KIND_UNSUPPORTED",
                    )
                }
            }

        internal fun isWavContainer(bytes: ByteArray): Boolean =
            bytes.size >= 12 &&
                bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
                bytes[8] == 'W'.code.toByte() && bytes[9] == 'A'.code.toByte() &&
                bytes[10] == 'V'.code.toByte() && bytes[11] == 'E'.code.toByte()

        internal fun extractPcm16FromWavOrRaw(bytes: ByteArray): ByteArray {
            if (!isWavContainer(bytes) || bytes.size <= 44) return bytes
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            var pos = 12
            while (pos + 8 <= bytes.size) {
                val id = String(bytes, pos, 4, Charsets.US_ASCII)
                val size = buf.getInt(pos + 4).coerceAtLeast(0)
                val dataStart = pos + 8
                if (id == "data" && dataStart <= bytes.size) {
                    val end = (dataStart + size).coerceAtMost(bytes.size)
                    return bytes.copyOfRange(dataStart, end)
                }
                val padded = size + (size and 1)
                val next = dataStart + padded
                if (next <= pos) break
                pos = next
            }
            return bytes.copyOfRange(44, bytes.size)
        }
    }
}
