package io.github.mangi.nexo.agent.cli

import android.content.Context
import android.webkit.MimeTypeMap
import io.github.mangi.nexo.agent.artifact.ArtifactBusEndpointBridges
import io.github.mangi.nexo.agent.cloud.CloudDocumentTools
import io.github.mangi.nexo.agent.cloud.CloudInputFile
import io.github.mangi.nexo.agent.cloud.CloudToolContext
import io.github.mangi.nexo.agent.media.AgentImageCodec
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.tool.VoiceSynthesisTool
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntime
import io.github.mangi.nexo.agent.voice.SpeechCredentialPolicy
import io.github.mangi.nexo.agent.voice.recognizeSpeechFile
import io.github.mangi.nexo.data.model.AsrProvider
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactBus
import io.github.zhh_lgtm.nexo.voice.pcmToWav
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal class CliMediaHost(
    private val ctx: Context,
    private val artifactBus: ArtifactBus,
) {
    suspend fun runHostAsr(audioPath: String, mode: String, language: String?): JSONObject = withContext(Dispatchers.IO) {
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
            val pcm16 = SpeechCliBridgeHandler.extractPcm16kMono(rawBytes)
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

    suspend fun runHostTts(
        text: String,
        outPath: String,
        voice: String?,
        language: String?,
        localOnly: Boolean,
        runId: String?,
    ): JSONObject = withContext(Dispatchers.IO) {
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
        writeCliSpeechOutput(target, wavBytes)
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

    suspend fun runHostOcr(imagePath: String, localOnly: Boolean, modelId: String?): JSONObject = withContext(Dispatchers.IO) {
        val file = NexoCliWorkspacePathResolver.resolveExistingWorkspaceFile(ctx, imagePath)
            ?: error("Workspace image file not found: $imagePath")
        if (!localOnly && modelId.isNullOrBlank()) {
            val cloudCfg = cliResult { CloudToolsSettingsRepository.resolveRuntimeConfig(ctx) }.getOrNull()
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
                val ocrRes = CloudDocumentTools.executeConfigured(
                    cloudCtx,
                    config = cloudCfg,
                    args = JSONObject()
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

    suspend fun runHostVisionAsk(
        imagePath: String,
        prompt: String,
        localOnly: Boolean,
        modelId: String?,
    ): JSONObject = withContext(Dispatchers.IO) {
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

// Serialize the atomic rename only. Concurrent replacements of an open destination can fail on Windows.
private val speechPublicationLock = Any()

internal fun writeCliSpeechOutput(target: File, wavBytes: ByteArray) {
    val destination = target.toPath()
    val tmp = Files.createTempFile(requireNotNull(destination.parent), ".tts-", ".tmp")
    try {
        Files.write(tmp, wavBytes, LinkOption.NOFOLLOW_LINKS, StandardOpenOption.WRITE)
        synchronized(speechPublicationLock) {
            Files.move(tmp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(tmp)
    }
}
