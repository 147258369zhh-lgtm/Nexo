package io.github.mangi.nexo.agent.cli

import android.content.Context
import android.webkit.MimeTypeMap
import io.github.mangi.nexo.agent.artifact.ArtifactBusEndpointBridges
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.cloud.CloudDocumentTools
import io.github.mangi.nexo.agent.cloud.CloudInputFile
import io.github.mangi.nexo.agent.cloud.CloudToolContext
import io.github.mangi.nexo.agent.media.AgentImageCodec
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.tool.VoiceSynthesisTool
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntime
import io.github.mangi.nexo.agent.voice.SpeechCredentialPolicy
import io.github.mangi.nexo.agent.voice.pcmToWav
import io.github.mangi.nexo.agent.voice.recognizeSpeechFile
import io.github.mangi.nexo.data.model.AsrProvider
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactBus
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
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

internal class SpeechCliBridgeHandler(
    private val context: Context? = null,
    private val artifactBus: ArtifactBus = NexoArtifactBus.shared,
    private val asrRunner: (suspend (audioPath: String, mode: String, language: String?) -> JSONObject)? = null,
    private val ttsRunner: (suspend (text: String, outPath: String, voice: String?, language: String?, localOnly: Boolean) -> JSONObject)? = null,
) : CliBridgeHandler {
    override val namespace: String = "speech"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("speech", "asr", "Transcribe an audio file using Nexo local Sherpa-ONNX or cloud ASR", EffectClass.READ),
        CliBridgeCommand("speech", "tts", "Synthesize speech to a WAV file in /workspace", EffectClass.REVERSIBLE_WRITE),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "asr" -> handleAsr(request)
        "tts" -> handleTts(request)
        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported speech action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun handleAsr(request: CliBridgeRequest): CliBridgeResponse {
        val audioPath = (request.args["path"] ?: request.args["file"] ?: request.positional.firstOrNull()).orEmpty().trim()
        if (audioPath.isBlank()) {
            return CliBridgeResponse.error("MISSING_AUDIO_PATH", "Usage: nexo speech asr <audio-path> [--local|--cloud]")
        }
        val mode = when {
            request.args["local"].equals("true", ignoreCase = true) -> "local"
            request.args["cloud"].equals("true", ignoreCase = true) -> "cloud"
            else -> "auto"
        }
        val language = request.args["language"]?.trim()?.takeIf(String::isNotEmpty)
        return runCatching {
            val payload = asrRunner?.invoke(audioPath, mode, language) ?: runHostAsr(audioPath, mode, language)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("SPEECH_ASR_FAILED", err.message ?: "Speech transcription failed")
        }
    }

    private suspend fun runHostAsr(audioPath: String, mode: String, language: String?): JSONObject = withContext(Dispatchers.IO) {
        val ctx = requireNotNull(context) { "Speech context unavailable" }
        val file = NexoCliWorkspacePathResolver.resolveExistingWorkspaceFile(ctx, audioPath)
            ?: error("Workspace audio file not found: $audioPath")
        val maxAudioMb = io.github.mangi.nexo.data.repository.AgentRuntimeLimitsStore.current()
            .fileAttachmentMaxMb.coerceAtLeast(32)
        val maxAudioBytes = maxAudioMb.toLong() * 1024L * 1024L
        require(file.length() in 44L..maxAudioBytes) { "音频文件大小无效或超过 $maxAudioMb MiB 上限" }
        val rawBytes = file.readBytes()
        val baseSettings = SpeechSettingsRepository.settings()
        val settings = if (!language.isNullOrBlank()) baseSettings.copy(language = language) else baseSettings
        val useLocal = when (mode) {
            "local" -> true
            "cloud" -> false
            else -> settings.asr == AsrProvider.LOCAL || LocalSpeechRuntime.isLocalAsrReady(settings)
        }
        val text = if (useLocal) {
            require(LocalSpeechRuntime.isLocalAsrReady(settings)) { "本地离线语音识别模型未就绪，请先在语音设置中安装" }
            val pcm16 = extractPcm16kMono(rawBytes)
            LocalSpeechRuntime.transcribe(settings, pcm16)
        } else {
            val stored = SpeechSettingsRepository.credentials(ctx)
            val resolved = SpeechCredentialPolicy.resolve(ctx, settings, stored, synthesis = false)
            recognizeSpeechFile(ctx, settings, resolved, rawBytes) {}
        }
        JSONObject()
            .put("mode", if (useLocal) "local" else "cloud")
            .put("audio_path", NexoCliWorkspacePathResolver.toGuestPath(ctx, file) ?: audioPath)
            .put("bytes", rawBytes.size)
            .put("text", text)
    }

    private suspend fun handleTts(request: CliBridgeRequest): CliBridgeResponse {
        val outPath = (request.args["out"] ?: request.args["output"]).orEmpty().trim()
        val text = (request.args["text"] ?: request.positional.joinToString(" ")).trim()
        if (text.isBlank() || outPath.isBlank()) {
            return CliBridgeResponse.error(
                "MISSING_ARGUMENT",
                "Usage: nexo speech tts <text> --out <workspace-wav-path> [--voice <id>] [--local]",
            )
        }
        val voice = request.args["voice"]?.trim()?.takeIf(String::isNotEmpty)
        val language = request.args["language"]?.trim()?.takeIf(String::isNotEmpty)
        val localOnly = request.args["local"].equals("true", ignoreCase = true)
        return runCatching {
            val payload = ttsRunner?.invoke(text, outPath, voice, language, localOnly)
                ?: runHostTts(text, outPath, voice, language, localOnly, request.runId)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("SPEECH_TTS_FAILED", err.message ?: "Speech synthesis failed")
        }
    }

    private suspend fun runHostTts(
        text: String,
        outPath: String,
        voice: String?,
        language: String?,
        localOnly: Boolean,
        runId: String?,
    ): JSONObject = withContext(Dispatchers.IO) {
        val ctx = requireNotNull(context) { "Speech context unavailable" }
        val target = NexoCliWorkspacePathResolver.resolveWritableWorkspaceTarget(ctx, outPath)
            ?: error("输出路径必须位于 /workspace 内：$outPath")
        target.parentFile?.mkdirs()
        val wavBytes: ByteArray
        val providerLabel: String
        val usedVoice: String
        if (localOnly) {
            val base = SpeechSettingsRepository.settings()
            val settings = base.copy(
                localTtsVoiceId = voice ?: base.localTtsVoiceId,
                localTtsLocale = language ?: base.localTtsLocale,
            )
            require(LocalSpeechRuntime.isLocalTtsReady(settings)) { "本地离线语音合成模型未就绪" }
            val pcm = ByteArrayOutputStream()
            LocalSpeechRuntime.synthesize(settings, text, { chunk -> pcm.write(chunk) })
            wavBytes = pcmToWav(pcm.toByteArray(), 24_000)
            providerLabel = "local"
            usedVoice = settings.localTtsVoiceId
        } else {
            val args = JSONObject().put("text", text)
            voice?.let { args.put("voice", it) }
            language?.let { args.put("language", it) }
            val synthesized = VoiceSynthesisTool.execute(ctx, args)
            require(synthesized.optBoolean("ok", false)) {
                synthesized.optString("message").ifBlank { "语音合成失败" }
            }
            val src = File(synthesized.getString("path"))
            wavBytes = src.readBytes()
            if (src.canonicalFile != target.canonicalFile) src.delete()
            providerLabel = synthesized.optString("provider", "tts")
            usedVoice = synthesized.optString("voice")
        }
        val tmp = File(target.parentFile, ".${target.name}.tmp")
        try {
            tmp.writeBytes(wavBytes)
            check(tmp.renameTo(target) || runCatching { tmp.copyTo(target, overwrite = true); true }.getOrDefault(false)) {
                "无法写入目标 WAV 文件"
            }
        } finally {
            tmp.delete()
        }
        val guestPath = NexoCliWorkspacePathResolver.toGuestPath(ctx, target) ?: outPath
        val handle = ArtifactBusEndpointBridges.registerWorkspaceFile(
            bus = artifactBus,
            hostPath = target.absolutePath,
            guestPath = guestPath,
            label = target.name,
            runId = runId,
            mimeType = "audio/wav",
            sizeBytes = target.length(),
            metadata = mapOf("source" to "nexo_cli_speech_tts", "provider" to providerLabel),
            workspaceRoot = NexoCliWorkspacePathResolver.workspaceRoot(ctx).absolutePath,
        )
        JSONObject()
            .put("path", guestPath)
            .put("guest_path", guestPath)
            .put("host_path", target.absolutePath)
            .put("handle_id", handle.id)
            .put("bytes", target.length())
            .put("mime_type", "audio/wav")
            .put("provider", providerLabel)
            .put("voice", usedVoice)
    }

    internal companion object {
        private const val MAX_AUDIO_BYTES = 32L * 1024 * 1024

        /** Parses standard PCM16 RIFF WAV into 16 kHz mono PCM16 bytes for local ASR runtimes. */
        internal fun extractPcm16kMono(wav: ByteArray): ByteArray {
            if (wav.size < 44 || String(wav, 0, 4, Charsets.US_ASCII) != "RIFF" || String(wav, 8, 4, Charsets.US_ASCII) != "WAVE") {
                return wav
            }
            val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
            var offset = 12
            var channels = 1
            var sampleRate = 16_000
            var bitsPerSample = 16
            var pcmStart = -1
            var pcmLen = 0
            while (offset + 8 <= wav.size) {
                val chunkId = String(wav, offset, 4, Charsets.US_ASCII)
                val chunkSize = buf.getInt(offset + 4).coerceAtLeast(0)
                val dataOffset = offset + 8
                if (chunkId == "fmt " && chunkSize >= 16 && dataOffset + 16 <= wav.size) {
                    channels = buf.getShort(dataOffset + 2).toInt().coerceAtLeast(1)
                    sampleRate = buf.getInt(dataOffset + 4).coerceAtLeast(8_000)
                    bitsPerSample = buf.getShort(dataOffset + 14).toInt()
                } else if (chunkId == "data") {
                    pcmStart = dataOffset
                    pcmLen = minOf(chunkSize, wav.size - dataOffset)
                    break
                }
                offset = dataOffset + chunkSize + (chunkSize and 1)
            }
            if (pcmStart < 0 || pcmLen < 2 || bitsPerSample != 16) return wav
            val totalFrames = pcmLen / (2 * channels)
            val mono = ShortArray(totalFrames) { frame ->
                var sum = 0
                for (ch in 0 until channels) {
                    sum += buf.getShort(pcmStart + (frame * channels + ch) * 2).toInt()
                }
                (sum / channels).toShort()
            }
            val resampled = if (sampleRate == 16_000) {
                mono
            } else {
                val outLen = ((totalFrames.toLong() * 16_000L) / sampleRate).toInt().coerceAtLeast(1)
                ShortArray(outLen) { idx ->
                    val srcPos = (idx.toDouble() * sampleRate) / 16_000.0
                    val lo = srcPos.toInt().coerceIn(0, mono.lastIndex)
                    val hi = (lo + 1).coerceAtMost(mono.lastIndex)
                    val frac = srcPos - lo
                    (mono[lo] + (mono[hi] - mono[lo]) * frac).toInt().toShort()
                }
            }
            val out = ByteArray(resampled.size * 2)
            ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(resampled)
            return out
        }
    }
}

internal class VisionCliBridgeHandler(
    private val context: Context? = null,
    private val ocrRunner: (suspend (imagePath: String, localOnly: Boolean, modelId: String?) -> JSONObject)? = null,
    private val askRunner: (suspend (imagePath: String, prompt: String, localOnly: Boolean, modelId: String?) -> JSONObject)? = null,
) : CliBridgeHandler {
    override val namespace: String = "vision"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("vision", "ocr", "Extract text from an image or document via Nexo OCR / vision pipeline", EffectClass.READ),
        CliBridgeCommand("vision", "ask", "Ask a question about an image using Nexo vision model pipeline", EffectClass.READ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "ocr" -> handleOcr(request)
        "ask" -> handleAsk(request)
        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported vision action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun handleOcr(request: CliBridgeRequest): CliBridgeResponse {
        val imagePath = (request.args["path"] ?: request.args["image"] ?: request.positional.firstOrNull()).orEmpty().trim()
        if (imagePath.isBlank()) {
            return CliBridgeResponse.error("MISSING_IMAGE_PATH", "Usage: nexo vision ocr <image-path> [--local] [--model <id>]")
        }
        val localOnly = request.args["local"].equals("true", ignoreCase = true)
        val modelId = request.args["model"]?.trim()?.takeIf(String::isNotEmpty)
        return runCatching {
            val payload = ocrRunner?.invoke(imagePath, localOnly, modelId) ?: runHostOcr(imagePath, localOnly, modelId)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("VISION_OCR_FAILED", err.message ?: "Vision OCR failed")
        }
    }

    private suspend fun handleAsk(request: CliBridgeRequest): CliBridgeResponse {
        val imagePath = (request.args["path"] ?: request.args["image"] ?: request.positional.getOrNull(0)).orEmpty().trim()
        val prompt = (
            request.args["prompt"]
                ?: if (request.args["path"] == null && request.args["image"] == null) {
                    request.positional.drop(1).joinToString(" ")
                } else {
                    request.positional.joinToString(" ")
                }
            ).trim()
        if (imagePath.isBlank() || prompt.isBlank()) {
            return CliBridgeResponse.error("MISSING_ARGUMENT", "Usage: nexo vision ask <image-path> <prompt> [--local] [--model <id>]")
        }
        val localOnly = request.args["local"].equals("true", ignoreCase = true)
        val modelId = request.args["model"]?.trim()?.takeIf(String::isNotEmpty)
        return runCatching {
            val payload = askRunner?.invoke(imagePath, prompt, localOnly, modelId)
                ?: runHostVisionAsk(imagePath, prompt, localOnly, modelId)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("VISION_ASK_FAILED", err.message ?: "Vision query failed")
        }
    }

    private suspend fun runHostOcr(imagePath: String, localOnly: Boolean, modelId: String?): JSONObject = withContext(Dispatchers.IO) {
        val ctx = requireNotNull(context) { "Vision context unavailable" }
        val file = NexoCliWorkspacePathResolver.resolveExistingWorkspaceFile(ctx, imagePath)
            ?: error("Workspace image file not found: $imagePath")
        if (!localOnly && modelId.isNullOrBlank()) {
            val cloudCfg = runCatching { CloudToolsSettingsRepository.resolveRuntimeConfig(ctx) }.getOrNull()
            if (cloudCfg != null && (cloudCfg.credentials.configured("deepseek") || cloudCfg.credentials.configured("baidu"))) {
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT))
                    ?: "image/png"
                val cloudCtx = CloudToolContext(
                    androidContext = ctx.applicationContext,
                    controller = AgentRunController(),
                    resolveInput = {
                        CloudInputFile(name = file.name, mimeType = mime, sizeBytes = file.length()) { file.inputStream() }
                    },
                    saveOutput = { _, _, _ -> JSONObject().put("ok", true) },
                    scopeKey = "cli-vision-ocr",
                )
                val ocrRes = CloudDocumentTools.execute(
                    cloudCtx,
                    JSONObject()
                        .put("operation", "ocr")
                        .put("file", file.name)
                        .put("request_id", "cli-ocr-${UUID.randomUUID().toString().take(12)}"),
                )
                if (ocrRes.optBoolean("ok", false)) {
                    return@withContext JSONObject()
                        .put("backend", "cloud:${ocrRes.optString("provider", "ocr")}")
                        .put("image_path", NexoCliWorkspacePathResolver.toGuestPath(ctx, file) ?: imagePath)
                        .put("text", ocrRes.optString("text"))
                }
            }
        }
        val asked = runHostVisionAsk(
            imagePath = imagePath,
            prompt = "请准确提取图片中的所有文字与表格内容，按原始排版输出纯文本或 Markdown，不要添加多余解释。",
            localOnly = localOnly,
            modelId = modelId,
        )
        JSONObject()
            .put("backend", "vision:${asked.optString("model")}")
            .put("image_path", asked.optString("image_path"))
            .put("text", asked.optString("content"))
    }

    private suspend fun runHostVisionAsk(
        imagePath: String,
        prompt: String,
        localOnly: Boolean,
        modelId: String?,
    ): JSONObject = withContext(Dispatchers.IO) {
        val ctx = requireNotNull(context) { "Vision context unavailable" }
        val file = NexoCliWorkspacePathResolver.resolveExistingWorkspaceFile(ctx, imagePath)
            ?: error("Workspace image file not found: $imagePath")
        val image = AgentImageCodec.fromToolFile(file, source = "nexo_cli_vision")
            ?: error("无法解码图片文件：$imagePath")
        val messages = JSONArray().put(AgentConversationCodec.userMessage(prompt, listOf(image)))
        val result = NexoCliModelBridge.complete(
            ctx,
            CliLlmCompletionRequest(
                messages = messages,
                modelId = modelId,
                localOnly = localOnly,
                requireVision = true,
            ),
        )
        JSONObject()
            .put("model", result.model)
            .put("local", result.isLocal)
            .put("image_path", NexoCliWorkspacePathResolver.toGuestPath(ctx, file) ?: imagePath)
            .put("content", result.content)
    }
}
