package io.github.mangi.nexo.agent.tool

import android.content.Context
import androidx.core.content.FileProvider
import io.github.zhh_lgtm.nexo.voice.pcmWavHeader
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import io.github.mangi.nexo.agent.voice.validateSpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.*
import org.json.JSONObject

/** 在 Agent 权限边界内把当前 TTS 配置转换为可以继续分享或播放的 WAV 文件。 */
object VoiceSynthesisExecution {
    private const val SAMPLE_RATE = 24_000
    private const val MAX_PCM_BYTES = 60 * 1024 * 1024
    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault())

    suspend fun execute(
        context: Context,
        args: JSONObject,
        workspace: File,
        settingsProvider: suspend () -> SpeechSettings,
        resolveCredentials: suspend (SpeechSettings) -> SpeechCredentials,
        pinnedProvider: TtsProvider?,
        synthesis: suspend (SpeechSettings, SpeechCredentials, String, (ByteArray) -> Unit) -> Unit,
    ): JSONObject = withContext(Dispatchers.IO) {
        val controller = RunExecutionScope.current()
        controller?.throwIfStopped()
        val owner = currentCoroutineContext().job
        val cancellation = controller?.registerCancel { owner.cancel() }
        try {
            val text = args.optString("text").trim()
            require(text.isNotEmpty()) { "text 不能为空" }
            require(text.length <= 10_000) { "单次语音合成最多 10,000 字" }
            val base = settingsProvider()
            if (pinnedProvider != null && base.tts != pinnedProvider) {
                return@withContext JSONObject().put("ok", false).put("code", "DIRECT_SPEECH_ROUTE_CHANGED")
            }
            require(base.tts != TtsProvider.NONE) { "请先在语音合成设置中选择服务" }
            val voice = args.optString("voice").trim().take(160)
            val language = args.optString("language").trim().take(32)
            val speed = args.optDouble("speed", base.localTtsRate.toDouble()).toFloat().coerceIn(0.5f, 2f)
            require(speed.isFinite()) { "语速必须为有效数字" }
            val settings = when (base.tts) {
                TtsProvider.DEEPSEEK -> if (voice.isBlank()) base else base.copy(deepSeekTts = base.deepSeekTts.copy(voice = voice))
                TtsProvider.XIAOMI -> if (voice.isBlank()) base else base.copy(xiaomiTts = base.xiaomiTts.copy(voice = voice))
                TtsProvider.BAIDU -> if (voice.isBlank()) base else base.copy(baiduTts = base.baiduTts.copy(
                    voice = voice.toIntOrNull() ?: throw IllegalArgumentException("百度音色须使用数字ID")))
                TtsProvider.TENCENT -> if (voice.isBlank()) base else base.copy(tencentTts = base.tencentTts.copy(
                    voice = voice.toIntOrNull() ?: throw IllegalArgumentException("腾讯音色须使用数字ID")))
                TtsProvider.IFLYTEK -> if (voice.isBlank()) base else base.copy(iflytekTts = base.iflytekTts.copy(voice = voice))
                TtsProvider.LOCAL -> base.copy(
                    localTtsVoiceId = voice.ifBlank { base.localTtsVoiceId },
                    localTtsLocale = language.ifBlank { base.localTtsLocale },
                    localTtsRate = speed,
                )
                TtsProvider.QWEN -> if (voice.isBlank()) base else base.copy(qwenVoice = voice)
                TtsProvider.DOUBAO -> if (voice.isBlank()) base else base.copy(doubaoVoice = voice)
                TtsProvider.GEMINI -> if (voice.isBlank()) base else base.copy(geminiTts = base.geminiTts.copy(voice = voice))
                TtsProvider.MINIMAX -> base.copy(minimaxTts = base.minimaxTts.copy(
                    voice = voice.ifBlank { base.minimaxTts.voice },
                    speed = speed,
                ))
                TtsProvider.AZURE -> base.copy(azureTts = base.azureTts.copy(
                    voice = voice.ifBlank { base.azureTts.voice }, locale = language.ifBlank { base.azureTts.locale },
                ))
                TtsProvider.NONE -> base
            }
            val credentials = resolveCredentials(settings)
            validateSpeechSettings(settings, credentials, synthesis = true)
            val pcm = ByteArrayOutputStream()
            synthesis(settings, credentials, text) { chunk ->
                owner.ensureActive()
                controller?.throwIfStopped()
                if (chunk.size > MAX_PCM_BYTES - pcm.size()) {
                    throw IllegalArgumentException("合成音频超过 60 MB，请缩短文本")
                }
                pcm.write(chunk)
            }
            require(pcm.size() > 0) { "语音服务没有返回音频" }
            currentCoroutineContext().ensureActive()
            controller?.throwIfStopped()
            val file = publishAudio(workspace, outputFileName(args.optString("output_name"), text), pcm) {
                owner.ensureActive()
                controller?.throwIfStopped()
            }
            JSONObject()
                .put("ok", true)
                .put("tool", "voice_synthesize")
                .put("path", file.absolutePath)
                .put("content_uri", FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.files",
                    file,
                ).toString())
                .put("mime_type", "audio/wav")
                .put("bytes", file.length())
                .put("duration_seconds", pcm.size().toDouble() / (SAMPLE_RATE * 2))
                .put("sample_rate_hz", SAMPLE_RATE)
                .put("provider", settings.tts.name.lowercase(Locale.ROOT))
                .put("voice", effectiveVoice(settings))
                .put("language", effectiveLanguage(settings))
                .put("speed", speed)
        } finally { cancellation?.close() }
    }

    private fun effectiveVoice(settings: SpeechSettings): String = when (settings.tts) {
        TtsProvider.DEEPSEEK -> settings.deepSeekTts.voice
        TtsProvider.XIAOMI -> settings.xiaomiTts.voice
        TtsProvider.BAIDU -> settings.baiduTts.voice.toString()
        TtsProvider.TENCENT -> settings.tencentTts.voice.toString()
        TtsProvider.IFLYTEK -> settings.iflytekTts.voice
        TtsProvider.LOCAL -> settings.localTtsVoiceId
        TtsProvider.QWEN -> settings.qwenVoice
        TtsProvider.DOUBAO -> settings.doubaoVoice
        TtsProvider.GEMINI -> settings.geminiTts.voice
        TtsProvider.MINIMAX -> settings.minimaxTts.voice
        TtsProvider.AZURE -> settings.azureTts.voice
        TtsProvider.NONE -> ""
    }

    private fun effectiveLanguage(settings: SpeechSettings): String =
        when (settings.tts) {
            TtsProvider.BAIDU -> "zh-CN"
            TtsProvider.IFLYTEK -> settings.iflytekTts.language
            TtsProvider.LOCAL -> settings.localTtsLocale
            TtsProvider.AZURE -> settings.azureTts.locale
            else -> settings.language
        }

    internal fun publishAudio(
        workspace: File,
        name: String,
        pcm: ByteArrayOutputStream,
        checkActive: () -> Unit,
    ): File {
        require(name.isNotEmpty() && name == File(name).name && name.endsWith(".wav"))
        val directory = File(workspace.canonicalFile, "audio")
        check(directory.canonicalFile == directory && !Files.isSymbolicLink(directory.toPath()))
        if (!directory.exists()) directory.mkdirs()
        require(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) { "无法创建音频目录" }
        val partial = Files.createTempFile(directory.toPath(), ".voice-", ".tmp")
        try {
            Files.newOutputStream(partial, NOFOLLOW_LINKS).use { output ->
                output.write(pcmWavHeader(pcm.size(), SAMPLE_RATE))
                pcm.writeTo(output)
            }
            return synchronized(publishLock) {
                checkActive()
                check(directory.canonicalFile == directory && Files.isRegularFile(partial, NOFOLLOW_LINKS))
                val target = uniqueFile(directory, name)
                Files.move(partial, target.toPath())
                target
            }
        } finally {
            Files.deleteIfExists(partial)
        }
    }

    private val publishLock = Any()

    internal fun outputFileName(requested: String, text: String): String {
        val fallback = text.take(12).replace(Regex("""[\\/:*?"<>|\p{Cntrl}\s]+"""), "-")
        val cleaned = requested.trim()
            .substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "-")
            .trim(' ', '.')
            .removeSuffix(".wav")
            .take(64)
            .ifBlank { "voice-${stamp.format(Instant.now())}-$fallback" }
        return "$cleaned.wav"
    }

    private fun uniqueFile(directory: File, name: String): File {
        val first = File(directory, name)
        if (Files.notExists(first.toPath(), NOFOLLOW_LINKS)) return first
        val stem = name.removeSuffix(".wav")
        return generateSequence(2) { it + 1 }
            .map { File(directory, "$stem-$it.wav") }
            .first { Files.notExists(it.toPath(), NOFOLLOW_LINKS) }
    }
}
