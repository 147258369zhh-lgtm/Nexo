package io.github.mangi.nexo.agent.voice

import io.github.zhh_lgtm.nexo.voice.collectSpeechAudio
import android.content.Context
import io.github.mangi.nexo.agent.model.LocalVoiceSlotMode
import io.github.mangi.nexo.data.model.AsrProvider as SettingsAsrProvider
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider as SettingsTtsProvider
import io.github.mangi.nexo.data.model.supportsLiveRecognition
import io.github.zhh_lgtm.nexo.kernel.api.*
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private const val TTS_SEGMENT_TIMEOUT_MS = 90_000L
private const val TTS_STREAM_TIMEOUT_MS = 20 * 60_000L

internal typealias StreamSttDelegate = suspend (SpeechSettings, SpeechCredentials, ReceiveChannel<ByteArray>, () -> Unit, (String) -> Unit, () -> Unit, Int) -> String
internal typealias FileSttDelegate = suspend (SpeechSettings, SpeechCredentials, ByteArray) -> String
internal typealias SegmentTtsDelegate = suspend (SpeechSettings, SpeechCredentials, String, (ByteArray) -> Unit) -> Unit
internal typealias StreamTtsDelegate = suspend (SpeechSettings, SpeechCredentials, List<String>, (ByteArray) -> Unit) -> Unit

internal data class SpeechSttDelegates(
    val qwenStream: StreamSttDelegate = ::recognizeSpeechStream,
    val qwenFile: suspend (Context, SpeechSettings, SpeechCredentials, ByteArray, (String) -> Unit) -> String = ::recognizeSpeechFile,
    val doubaoStream: StreamSttDelegate = ::recognizeSpeechStream,
    val localStream: suspend (SpeechSettings, ReceiveChannel<ByteArray>, Int, (String) -> Unit, LocalVoiceSlotMode) -> String =
        { s, f, ms, p, mode -> LocalSpeechRuntime.transcribeStream(s, f, ms, p, mode) },
    val localFile: suspend (SpeechSettings, ByteArray, (String) -> Unit, LocalVoiceSlotMode) -> String =
        { s, pcm, p, mode -> LocalSpeechRuntime.transcribe(s, pcm, p, mode) },
    val azureFile: FileSttDelegate = { s, c, wav -> recognizeAzure(s.azureAsr, c.azureAsr, wav) },
    val baiduFile: FileSttDelegate = { s, c, wav -> recognizeBaidu(s.baiduAsr, c.baiduAsrApiKey, c.baiduAsrSecretKey, wav) },
    val iflytekStream: StreamSttDelegate = { s, c, f, ready, preview, endpoint, ms ->
        recognizeIflytekStream(s.iflytekAsr, c.iflytekAsrApiKey, c.iflytekAsrApiSecret, f, ready, preview, endpoint, ms)
    },
    val iflytekFile: FileSttDelegate = { s, c, wav -> recognizeIflytek(s.iflytekAsr, c.iflytekAsrApiKey, c.iflytekAsrApiSecret, wav) },
    val tencentFile: FileSttDelegate = { s, c, wav -> recognizeTencent(s.tencentAsr, c.tencentAsrSecretId, c.tencentAsrSecretKey, wav) },
    val xiaomiFile: FileSttDelegate = { s, c, wav -> recognizeXiaomiMiMo(s.xiaomiAsr, c.xiaomiAsr, wav) },
    val deepSeekFile: FileSttDelegate = { s, c, wav -> recognizeDeepSeek(s.deepSeekAsr, c.deepSeekAsr, wav) },
)

internal data class SpeechTtsDelegates(
    val qwenSegment: SegmentTtsDelegate = ::synthesizeSpeech,
    val qwenStream: StreamTtsDelegate = ::streamSpeech,
    val doubaoSegment: SegmentTtsDelegate = ::synthesizeSpeech,
    val doubaoStream: StreamTtsDelegate = ::streamSpeech,
    val geminiSegment: SegmentTtsDelegate = { s, c, t, cb -> withTimeout(TTS_SEGMENT_TIMEOUT_MS) { synthesizeGemini(s.geminiTts, c.geminiTts, t, cb) } },
    val minimaxSegment: SegmentTtsDelegate = { s, c, t, cb -> withTimeout(TTS_SEGMENT_TIMEOUT_MS) { synthesizeMiniMax(s.minimaxTts, c.minimaxTts, t, cb) } },
    val localSegment: suspend (SpeechSettings, String, (ByteArray) -> Unit, LocalVoiceSlotMode) -> Unit =
        { s, t, cb, mode -> withTimeout(TTS_SEGMENT_TIMEOUT_MS) { LocalSpeechRuntime.synthesize(s, t, cb, mode) } },
    val localStream: suspend (SpeechSettings, List<String>, (ByteArray) -> Unit, LocalVoiceSlotMode) -> Unit =
        { s, chunks, cb, mode -> withTimeout(TTS_STREAM_TIMEOUT_MS) { LocalSpeechRuntime.synthesize(s, chunks.joinToString(""), cb, mode) } },
    val azureSegment: SegmentTtsDelegate = { s, c, t, cb -> withTimeout(TTS_SEGMENT_TIMEOUT_MS) { synthesizeAzure(s.azureTts, c.azureTts, t, cb) } },
    val baiduSegment: SegmentTtsDelegate = { s, c, t, cb -> withTimeout(TTS_SEGMENT_TIMEOUT_MS) { synthesizeBaidu(s.baiduTts, c.baiduTtsApiKey, c.baiduTtsSecretKey, t, cb) } },
    val iflytekSegment: SegmentTtsDelegate = { s, c, t, cb -> withTimeout(TTS_SEGMENT_TIMEOUT_MS) { synthesizeIflytek(s.iflytekTts, c.iflytekTtsApiKey, c.iflytekTtsApiSecret, t, cb) } },
    val tencentSegment: SegmentTtsDelegate = { s, c, t, cb -> withTimeout(TTS_SEGMENT_TIMEOUT_MS) { synthesizeTencent(s.tencentTts, c.tencentTtsSecretId, c.tencentTtsSecretKey, t, cb) } },
    val xiaomiSegment: SegmentTtsDelegate = { s, c, t, cb -> withTimeout(TTS_SEGMENT_TIMEOUT_MS) { synthesizeXiaomiMiMo(s.xiaomiTts, c.xiaomiTts, t, cb) } },
    val deepSeekSegment: SegmentTtsDelegate = { s, c, t, cb -> withTimeout(TTS_SEGMENT_TIMEOUT_MS) { synthesizeDeepSeek(s.deepSeekTts, c.deepSeekTts, t, cb) } },
)

/** Default unconfigured end-to-end realtime voice slot; replaced at runtime or in tests when a provider registers. */
internal object UnconfiguredRealtimeVoiceProvider : RealtimeVoiceProvider {
    override val id: String = "unconfigured-realtime-direct"
    override val displayName: String = "Realtime Direct (Unconfigured)"
    override val transportMode: VoiceTransportMode = VoiceTransportMode.REALTIME_DIRECT
    override fun isAvailable(): Boolean = false
    override suspend fun openSession(config: RealtimeVoiceSessionConfig): RealtimeVoiceSession =
        throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "尚未配置端到端实时语音服务")
}

/**
 * Canonical registry indexing all 11 speech vendors under [SttProvider] / [TtsProvider]
 * plus a pluggable [RealtimeVoiceProvider] direct slot.
 */
class SpeechVendorRegistry internal constructor(
    private val sttDelegates: SpeechSttDelegates = SpeechSttDelegates(),
    private val ttsDelegates: SpeechTtsDelegates = SpeechTtsDelegates(),
) {
    private val realtimeLock = ReentrantLock()
    private val realtimeProviders = LinkedHashMap<String, RealtimeVoiceProvider>()
    private var activeRealtimeId: String? = null

    fun descriptors(): List<VoiceVendorDescriptor> = DESCRIPTORS
    fun descriptor(vendorId: VoiceVendorId): VoiceVendorDescriptor = DESCRIPTOR_MAP.getValue(vendorId)
    fun sttVendors(): List<VoiceVendorId> = DESCRIPTORS.filter { it.supportsStt }.map { it.id }
    fun ttsVendors(): List<VoiceVendorId> = DESCRIPTORS.filter { it.supportsTts }.map { it.id }

    fun vendorIdFor(asr: SettingsAsrProvider): VoiceVendorId = when (asr) {
        SettingsAsrProvider.QWEN_REALTIME, SettingsAsrProvider.QWEN_FLASH, SettingsAsrProvider.QWEN_FILE -> VoiceVendorId.QWEN
        SettingsAsrProvider.DOUBAO -> VoiceVendorId.DOUBAO
        SettingsAsrProvider.LOCAL -> VoiceVendorId.LOCAL
        SettingsAsrProvider.AZURE -> VoiceVendorId.AZURE
        SettingsAsrProvider.BAIDU -> VoiceVendorId.BAIDU
        SettingsAsrProvider.IFLYTEK -> VoiceVendorId.IFLYTEK
        SettingsAsrProvider.TENCENT -> VoiceVendorId.TENCENT
        SettingsAsrProvider.XIAOMI -> VoiceVendorId.XIAOMI
        SettingsAsrProvider.DEEPSEEK -> VoiceVendorId.DEEPSEEK
    }

    fun vendorIdFor(tts: SettingsTtsProvider): VoiceVendorId? = when (tts) {
        SettingsTtsProvider.NONE -> null
        SettingsTtsProvider.QWEN -> VoiceVendorId.QWEN
        SettingsTtsProvider.DOUBAO -> VoiceVendorId.DOUBAO
        SettingsTtsProvider.GEMINI -> VoiceVendorId.GEMINI
        SettingsTtsProvider.MINIMAX -> VoiceVendorId.MINIMAX
        SettingsTtsProvider.LOCAL -> VoiceVendorId.LOCAL
        SettingsTtsProvider.AZURE -> VoiceVendorId.AZURE
        SettingsTtsProvider.BAIDU -> VoiceVendorId.BAIDU
        SettingsTtsProvider.IFLYTEK -> VoiceVendorId.IFLYTEK
        SettingsTtsProvider.TENCENT -> VoiceVendorId.TENCENT
        SettingsTtsProvider.XIAOMI -> VoiceVendorId.XIAOMI
        SettingsTtsProvider.DEEPSEEK -> VoiceVendorId.DEEPSEEK
    }

    fun createSttProvider(
        context: Context, settings: SpeechSettings, credentials: SpeechCredentials,
        slotMode: LocalVoiceSlotMode = LocalVoiceSlotMode.COOPERATIVE,
    ): SttProvider = requireNotNull(createSttProvider(vendorIdFor(settings.asr), context, settings, credentials, slotMode))

    fun createSttProvider(
        vendorId: VoiceVendorId, context: Context, settings: SpeechSettings, credentials: SpeechCredentials,
        slotMode: LocalVoiceSlotMode = LocalVoiceSlotMode.COOPERATIVE,
    ): SttProvider? {
        val desc = descriptor(vendorId)
        if (!desc.supportsStt) return null
        val effectiveAsr = resolveAsrEnum(vendorId, settings.asr)
        val effectiveSettings = if (settings.asr == effectiveAsr) settings else settings.copy(asr = effectiveAsr)
        return DelegatingSttProvider(vendorId, desc, effectiveAsr, context, effectiveSettings, credentials, slotMode)
    }

    fun createTtsProvider(
        settings: SpeechSettings, credentials: SpeechCredentials,
        slotMode: LocalVoiceSlotMode = LocalVoiceSlotMode.COOPERATIVE,
    ): TtsProvider? = vendorIdFor(settings.tts)?.let { createTtsProvider(it, settings, credentials, slotMode) }

    fun createTtsProvider(
        vendorId: VoiceVendorId, settings: SpeechSettings, credentials: SpeechCredentials,
        slotMode: LocalVoiceSlotMode = LocalVoiceSlotMode.COOPERATIVE,
    ): TtsProvider {
        val desc = descriptor(vendorId)
        val effectiveTts = resolveTtsEnum(vendorId)
        val effectiveSettings = if (settings.tts == effectiveTts) settings else settings.copy(tts = effectiveTts)
        return DelegatingTtsProvider(vendorId, desc, effectiveSettings, credentials, slotMode)
    }

    suspend fun recognizeStream(
        context: Context, settings: SpeechSettings, credentials: SpeechCredentials, frames: ReceiveChannel<ByteArray>,
        onReady: () -> Unit, onPreview: (String) -> Unit, onEndpoint: () -> Unit, endpointSilenceMs: Int,
        slotMode: LocalVoiceSlotMode = LocalVoiceSlotMode.COOPERATIVE,
    ): String = createSttProvider(context, settings, credentials, slotMode).transcribeStream(
        frames, SttRequest(settings.language, endpointSilenceMs = endpointSilenceMs, liveStreaming = settings.asr.supportsLiveRecognition()),
        onReady, onPreview, onEndpoint,
    ).text

    suspend fun recognizeFile(
        context: Context, settings: SpeechSettings, credentials: SpeechCredentials, wav: ByteArray,
        onProgress: (String) -> Unit, slotMode: LocalVoiceSlotMode = LocalVoiceSlotMode.COOPERATIVE,
    ): String = createSttProvider(context, settings, credentials, slotMode).transcribeFile(wav, SttRequest(settings.language), onProgress).text

    suspend fun synthesize(
        settings: SpeechSettings, credentials: SpeechCredentials, text: String,
        slotMode: LocalVoiceSlotMode = LocalVoiceSlotMode.COOPERATIVE, onAudio: (ByteArray) -> Unit,
    ) {
        val provider = createTtsProvider(settings, credentials, slotMode)
            ?: throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "请先选择语音播报服务")
        provider.synthesize(TtsRequest(text = text), onAudio)
    }

    suspend fun streamSynthesize(
        settings: SpeechSettings, credentials: SpeechCredentials, chunks: List<String>,
        slotMode: LocalVoiceSlotMode = LocalVoiceSlotMode.COOPERATIVE, onAudio: (ByteArray) -> Unit,
    ) {
        val provider = createTtsProvider(settings, credentials, slotMode)
            ?: throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "请先选择语音播报服务")
        provider.synthesizeStream(chunks, TtsRequest(text = chunks.joinToString("")), onAudio)
    }

    fun registerRealtimeProvider(provider: RealtimeVoiceProvider, setActive: Boolean = true) = realtimeLock.withLock {
        realtimeProviders[provider.id] = provider
        if (setActive || activeRealtimeId == null) activeRealtimeId = provider.id
    }

    fun unregisterRealtimeProvider(providerId: String) = realtimeLock.withLock {
        realtimeProviders.remove(providerId)
        if (activeRealtimeId == providerId) activeRealtimeId = realtimeProviders.keys.firstOrNull()
    }

    fun realtimeProviders(): List<RealtimeVoiceProvider> = realtimeLock.withLock { realtimeProviders.values.toList() }
    fun activeRealtimeProvider(): RealtimeVoiceProvider = resolveRealtimeProvider(null)

    fun resolveRealtimeProvider(providerId: String? = null): RealtimeVoiceProvider = realtimeLock.withLock {
        if (providerId != null) realtimeProviders[providerId] ?: UnconfiguredRealtimeVoiceProvider
        else activeRealtimeId?.let { realtimeProviders[it] } ?: UnconfiguredRealtimeVoiceProvider
    }

    fun clearRealtimeProviders() = realtimeLock.withLock {
        realtimeProviders.clear()
        activeRealtimeId = null
    }

    private inner class DelegatingSttProvider(
        override val vendorId: VoiceVendorId,
        private val descriptor: VoiceVendorDescriptor,
        private val effectiveAsr: SettingsAsrProvider,
        private val context: Context,
        private val settings: SpeechSettings,
        private val credentials: SpeechCredentials,
        private val slotMode: LocalVoiceSlotMode,
    ) : SttProvider {
        override val displayName: String get() = descriptor.displayName
        override val transportMode: VoiceTransportMode get() = descriptor.transportMode
        override val supportsLiveStreaming: Boolean get() = effectiveAsr.supportsLiveRecognition()

        override fun isAvailable(): Boolean = runCatching {
            validateSpeechSettings(settings.copy(recognitionEnabled = true), credentials, synthesis = false)
        }.isSuccess

        override suspend fun transcribeFile(wavAudio: ByteArray, request: SttRequest, onProgress: (String) -> Unit): SttResult {
            val text = when (vendorId) {
                VoiceVendorId.QWEN -> {
                    val fileSettings = if (effectiveAsr == SettingsAsrProvider.QWEN_REALTIME) settings.copy(asr = SettingsAsrProvider.QWEN_FLASH) else settings
                    sttDelegates.qwenFile(context, fileSettings, credentials, wavAudio, onProgress)
                }
                VoiceVendorId.DOUBAO -> streamWavThroughDoubao(wavAudio, request, onProgress)
                VoiceVendorId.LOCAL -> sttDelegates.localFile(settings, stripWavHeaderIfPresent(wavAudio), onProgress, slotMode)
                VoiceVendorId.AZURE -> fileIo("正在识别", onProgress) { sttDelegates.azureFile(settings, credentials, wavAudio) }
                VoiceVendorId.BAIDU -> fileIo(null, onProgress) { sttDelegates.baiduFile(settings, credentials, wavAudio) }
                VoiceVendorId.IFLYTEK -> fileIo(null, onProgress) { sttDelegates.iflytekFile(settings, credentials, wavAudio) }
                VoiceVendorId.TENCENT -> fileIo(null, onProgress) { sttDelegates.tencentFile(settings, credentials, wavAudio) }
                VoiceVendorId.XIAOMI -> fileIo(null, onProgress) { sttDelegates.xiaomiFile(settings, credentials, wavAudio) }
                VoiceVendorId.DEEPSEEK -> fileIo("正在上传完整录音并识别", onProgress) { sttDelegates.deepSeekFile(settings, credentials, wavAudio) }
                VoiceVendorId.GEMINI, VoiceVendorId.MINIMAX ->
                    throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "${descriptor.displayName} 仅支持语音播报")
            }
            return SttResult(text = text, vendorId = vendorId, transportMode = transportMode, isFinal = true)
        }

        override suspend fun transcribeStream(
            frames: ReceiveChannel<ByteArray>, request: SttRequest,
            onReady: () -> Unit, onPreview: (String) -> Unit, onEndpoint: () -> Unit,
        ): SttResult {
            val text = when (effectiveAsr) {
                SettingsAsrProvider.QWEN_REALTIME -> sttDelegates.qwenStream(settings, credentials, frames, onReady, onPreview, onEndpoint, request.endpointSilenceMs)
                SettingsAsrProvider.DOUBAO -> sttDelegates.doubaoStream(settings, credentials, frames, onReady, onPreview, onEndpoint, request.endpointSilenceMs)
                SettingsAsrProvider.IFLYTEK -> sttDelegates.iflytekStream(settings, credentials, frames, onReady, onPreview, onEndpoint, request.endpointSilenceMs)
                SettingsAsrProvider.LOCAL -> {
                    onReady()
                    withTimeout(STT_LOCAL_TIMEOUT_MS) { sttDelegates.localStream(settings, frames, request.endpointSilenceMs, onPreview, slotMode) }
                }
                else -> {
                    onReady()
                    val wav = withTimeout(STT_LOCAL_TIMEOUT_MS) { collectSpeechAudio(frames) }
                    return transcribeFile(wav, request, onProgress = {})
                }
            }
            return SttResult(text = text, vendorId = vendorId, transportMode = transportMode, isFinal = true)
        }

        private suspend fun fileIo(progress: String?, onProgress: (String) -> Unit, block: suspend () -> String): String =
            withContext(Dispatchers.IO) { withTimeout(STT_FILE_TIMEOUT_MS) { progress?.let(onProgress); block() } }

        private suspend fun streamWavThroughDoubao(wavAudio: ByteArray, request: SttRequest, onProgress: (String) -> Unit): String = coroutineScope {
            onProgress("正在识别")
            val pcm = stripWavHeaderIfPresent(wavAudio)
            val frames = Channel<ByteArray>(Channel.UNLIMITED)
            val feeder = launch { try { frames.send(pcm) } finally { frames.close() } }
            try { sttDelegates.doubaoStream(settings, credentials, frames, {}, {}, {}, request.endpointSilenceMs) }
            finally { feeder.cancel(); frames.cancel() }
        }
    }

    private inner class DelegatingTtsProvider(
        override val vendorId: VoiceVendorId,
        private val descriptor: VoiceVendorDescriptor,
        private val settings: SpeechSettings,
        private val credentials: SpeechCredentials,
        private val slotMode: LocalVoiceSlotMode,
    ) : TtsProvider {
        override val displayName: String get() = descriptor.displayName
        override val transportMode: VoiceTransportMode get() = descriptor.transportMode
        override val supportsStreamingSession: Boolean get() = descriptor.supportsStreamingTts

        override fun isAvailable(): Boolean = runCatching {
            validateSpeechSettings(settings, credentials, synthesis = true)
        }.isSuccess

        override suspend fun synthesize(request: TtsRequest, onAudioChunk: (ByteArray) -> Unit) = when (vendorId) {
            VoiceVendorId.QWEN -> ttsDelegates.qwenSegment(settings, credentials, request.text, onAudioChunk)
            VoiceVendorId.DOUBAO -> ttsDelegates.doubaoSegment(settings, credentials, request.text, onAudioChunk)
            VoiceVendorId.GEMINI -> ttsDelegates.geminiSegment(settings, credentials, request.text, onAudioChunk)
            VoiceVendorId.MINIMAX -> ttsDelegates.minimaxSegment(settings, credentials, request.text, onAudioChunk)
            VoiceVendorId.LOCAL -> ttsDelegates.localSegment(settings, request.text, onAudioChunk, slotMode)
            VoiceVendorId.AZURE -> ttsDelegates.azureSegment(settings, credentials, request.text, onAudioChunk)
            VoiceVendorId.BAIDU -> ttsDelegates.baiduSegment(settings, credentials, request.text, onAudioChunk)
            VoiceVendorId.IFLYTEK -> ttsDelegates.iflytekSegment(settings, credentials, request.text, onAudioChunk)
            VoiceVendorId.TENCENT -> ttsDelegates.tencentSegment(settings, credentials, request.text, onAudioChunk)
            VoiceVendorId.XIAOMI -> ttsDelegates.xiaomiSegment(settings, credentials, request.text, onAudioChunk)
            VoiceVendorId.DEEPSEEK -> ttsDelegates.deepSeekSegment(settings, credentials, request.text, onAudioChunk)
        }

        override suspend fun synthesizeStream(chunks: List<String>, request: TtsRequest, onAudioChunk: (ByteArray) -> Unit) = when (vendorId) {
            VoiceVendorId.QWEN -> ttsDelegates.qwenStream(settings, credentials, chunks, onAudioChunk)
            VoiceVendorId.DOUBAO -> ttsDelegates.doubaoStream(settings, credentials, chunks, onAudioChunk)
            VoiceVendorId.LOCAL -> ttsDelegates.localStream(settings, chunks, onAudioChunk, slotMode)
            else -> throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "当前语音服务使用逐段流式合成")
        }
    }

    private fun resolveAsrEnum(vendorId: VoiceVendorId, current: SettingsAsrProvider): SettingsAsrProvider = when (vendorId) {
        VoiceVendorId.QWEN -> if (current in QWEN_ASR_PROVIDERS) current else SettingsAsrProvider.QWEN_REALTIME
        VoiceVendorId.DOUBAO -> SettingsAsrProvider.DOUBAO
        VoiceVendorId.LOCAL -> SettingsAsrProvider.LOCAL
        VoiceVendorId.AZURE -> SettingsAsrProvider.AZURE
        VoiceVendorId.BAIDU -> SettingsAsrProvider.BAIDU
        VoiceVendorId.IFLYTEK -> SettingsAsrProvider.IFLYTEK
        VoiceVendorId.TENCENT -> SettingsAsrProvider.TENCENT
        VoiceVendorId.XIAOMI -> SettingsAsrProvider.XIAOMI
        VoiceVendorId.DEEPSEEK -> SettingsAsrProvider.DEEPSEEK
        VoiceVendorId.GEMINI, VoiceVendorId.MINIMAX -> throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "$vendorId 不支持语音识别")
    }

    private fun resolveTtsEnum(vendorId: VoiceVendorId): SettingsTtsProvider = when (vendorId) {
        VoiceVendorId.QWEN -> SettingsTtsProvider.QWEN
        VoiceVendorId.DOUBAO -> SettingsTtsProvider.DOUBAO
        VoiceVendorId.GEMINI -> SettingsTtsProvider.GEMINI
        VoiceVendorId.MINIMAX -> SettingsTtsProvider.MINIMAX
        VoiceVendorId.LOCAL -> SettingsTtsProvider.LOCAL
        VoiceVendorId.AZURE -> SettingsTtsProvider.AZURE
        VoiceVendorId.BAIDU -> SettingsTtsProvider.BAIDU
        VoiceVendorId.IFLYTEK -> SettingsTtsProvider.IFLYTEK
        VoiceVendorId.TENCENT -> SettingsTtsProvider.TENCENT
        VoiceVendorId.XIAOMI -> SettingsTtsProvider.XIAOMI
        VoiceVendorId.DEEPSEEK -> SettingsTtsProvider.DEEPSEEK
    }

    companion object {
        val shared = SpeechVendorRegistry()

        @androidx.annotation.VisibleForTesting
        fun withQwenSynthesis(synthesize: suspend (SpeechSettings, SpeechCredentials, String, (ByteArray) -> Unit) -> Unit) =
            SpeechVendorRegistry(ttsDelegates = SpeechTtsDelegates(qwenSegment = synthesize))

        private const val STT_LOCAL_TIMEOUT_MS = 65_000L
        private const val STT_FILE_TIMEOUT_MS = 300_000L
        private val QWEN_ASR_PROVIDERS = setOf(SettingsAsrProvider.QWEN_REALTIME, SettingsAsrProvider.QWEN_FLASH, SettingsAsrProvider.QWEN_FILE)

        private val DESCRIPTORS: List<VoiceVendorDescriptor> = listOf(
            VoiceVendorDescriptor(VoiceVendorId.QWEN, "Qwen (DashScope)", true, true, supportsLiveStt = true, supportsStreamingTts = true),
            VoiceVendorDescriptor(VoiceVendorId.DOUBAO, "Doubao (Volcengine)", true, true, supportsLiveStt = true, supportsStreamingTts = true),
            VoiceVendorDescriptor(VoiceVendorId.GEMINI, "Google Gemini", false, true),
            VoiceVendorDescriptor(VoiceVendorId.MINIMAX, "MiniMax", false, true),
            VoiceVendorDescriptor(VoiceVendorId.LOCAL, "Local On-Device", true, true, supportsLiveStt = true, supportsStreamingTts = true, transportMode = VoiceTransportMode.LOCAL_MODEL),
            VoiceVendorDescriptor(VoiceVendorId.AZURE, "Azure Speech", true, true),
            VoiceVendorDescriptor(VoiceVendorId.BAIDU, "Baidu Speech", true, true),
            VoiceVendorDescriptor(VoiceVendorId.IFLYTEK, "iFlytek (Xunfei)", true, true, supportsLiveStt = true),
            VoiceVendorDescriptor(VoiceVendorId.TENCENT, "Tencent Cloud Speech", true, true),
            VoiceVendorDescriptor(VoiceVendorId.XIAOMI, "Xiaomi MiMo", true, true),
            VoiceVendorDescriptor(VoiceVendorId.DEEPSEEK, "DeepSeek Speech", true, true),
        )
        private val DESCRIPTOR_MAP: Map<VoiceVendorId, VoiceVendorDescriptor> = DESCRIPTORS.associateBy { it.id }

        private fun stripWavHeaderIfPresent(audio: ByteArray): ByteArray =
            if (audio.size > 44 && String(audio, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(audio, 8, 4, Charsets.US_ASCII) == "WAVE"
            ) audio.copyOfRange(44, audio.size) else audio
    }
}
