package io.github.mangi.nexo.agent.voice

import io.github.zhh_lgtm.nexo.voice.collectSpeechAudio
import io.github.mangi.nexo.agent.runtime.RuntimePhase
import io.github.mangi.nexo.agent.runtime.RuntimePhaseMetrics
import io.github.mangi.nexo.agent.runtime.RuntimePhaseOutcome
import io.github.zhh_lgtm.nexo.voice.SpeechAudioCapture
import io.github.zhh_lgtm.nexo.voice.speechFrameChannel
import android.content.Context
import io.github.mangi.nexo.agent.model.LocalVoiceSlotMode
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.model.AsrProvider
import io.github.mangi.nexo.data.model.supportsLiveRecognition
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.zhh_lgtm.nexo.kernel.api.SttRequest
import io.github.zhh_lgtm.nexo.kernel.api.VoiceSessionSurface
import io.github.zhh_lgtm.nexo.kernel.api.VoiceTransportMode
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.coroutineScope

internal data class SpeechInputState(
    val phase: NexoSpeechPhase = NexoSpeechPhase.IDLE,
    val preview: String = "",
    val level: Float = 0f,
    val waveform: FloatArray = FloatArray(WAVEFORM_SAMPLES),
    val progress: String = "",
    val error: String? = null,
    val configureAvailable: Boolean = false,
) {
    val active: Boolean get() = phase != NexoSpeechPhase.IDLE

    companion object {
        const val WAVEFORM_SAMPLES = 128
    }
}

internal class SpeechInputController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val automaticEndpoint: Boolean = false,
    private val beforeCapture: () -> Unit = {},
    private val afterCapture: () -> Unit = {},
    private val refiner: SpeechTranscriptRefiner = SpeechTranscriptRefiner(context = context),
    private val createRecorder: () -> SpeechAudioCapture = ::SpeechRecorder,
    private val duplexAudioGroup: Any? = null,
    private val recognizeStream: (suspend (
        SpeechSettings,
        SpeechCredentials,
        ReceiveChannel<ByteArray>,
        () -> Unit,
        (String) -> Unit,
        () -> Unit,
        Int,
    ) -> String)? = null,
    private val onPreview: (String) -> Unit = {},
    private val measurePhase: suspend (RuntimePhase, suspend () -> String) -> String = { phase, block ->
        RuntimePhaseMetrics.measure(context, phase, block)
    },
    private val vendorRegistry: SpeechVendorRegistry = SpeechVendorRegistry.shared,
    private val sessionEngine: VoiceSessionEngine? = null,
    private val sessionSurface: VoiceSessionSurface = VoiceSessionSurface.CHAT_COMPOSER,
    private val sessionOwnerId: String = "speech-input-${UUID.randomUUID()}",
    private val localSlotMode: LocalVoiceSlotMode = LocalVoiceSlotMode.COOPERATIVE,
    private val onSessionFinished: () -> Unit = {},
    private val onResult: (String) -> Unit,
) {
    private val mutableState = MutableStateFlow(SpeechInputState())
    val state = mutableState.asStateFlow()
    private var generation = 0L
    private var finishRequested = false
    private var job: Job? = null
    private var recorder: SpeechAudioCapture? = null
    private var lease: SpeechAudioLease? = null
    private var capturing = false
    private var sessionFinishedNotified = true

    /**
     * [holdToTalk] 表示用户按住说话：松手才结束，期间的停顿不会自动发送。
     * 停顿自动发送只对构造时声明 [automaticEndpoint] 的入口生效，聊天听写始终等待用户确认。
     */
    fun start(settings: SpeechSettings? = null, credentials: SpeechCredentials? = null, holdToTalk: Boolean = false,
        capturedAudio: SpeechAudioCapture? = null) {
        cancel()
        sessionFinishedNotified = false
        recorder = capturedAudio
        val session = generation
        mutableState.value = SpeechInputState(phase = NexoSpeechPhase.STARTING, progress = "正在连接")
        job = scope.launch(Dispatchers.Main.immediate) {
            try {
                val config = settings ?: SpeechSettingsRepository.settings()
                if (!config.recognitionEnabled) return@launch
                val vendorId = vendorRegistry.vendorIdFor(config.asr)
                val transportMode = if (config.asr == AsrProvider.LOCAL) VoiceTransportMode.LOCAL_MODEL else VoiceTransportMode.ONLINE
                sessionEngine?.publishStarting(sessionSurface, sessionOwnerId, transportMode, sttVendor = vendorId)
                val secrets = loadSpeechRecognitionProfile(context, config, credentials).credentials
                lease = SpeechAudioLease(
                    context = context,
                    duplexGroup = duplexAudioGroup,
                    interruptOnBecomingNoisy = false,
                    voiceCommunication = duplexAudioGroup != null && SpeechBargeInMonitor.isCommunicationCaptureActive,
                ) { cancel() }.also { it.acquire(playback = false, requestFocus = true) }
                val endpointSilenceMs = if (automaticEndpoint && !holdToTalk && config.asr.supportsLiveRecognition()) config.autoSendSilenceMs else 0
                val audio = capturedAudio ?: createRecorder()
                recorder = audio
                fun update(transform: (SpeechInputState) -> SpeechInputState) {
                    scope.launch(Dispatchers.Main.immediate) {
                        if (generation == session) {
                            val previous = mutableState.value
                            val next = transform(previous)
                            mutableState.value = next
                            if (next.preview != previous.preview && next.preview.isNotBlank()) onPreview(next.preview)
                        }
                    }
                }
                // The recorder already enforces the 60-second PCM limit. Keep the hand-off
                // lossless while local inference is slower than real time so the capture loop
                // never turns transient ASR latency into a BACKPRESSURE failure.
                val recognitionFrames = speechFrameChannel()
                val text = measurePhase(RuntimePhase.VOICE_CAPTURE_AND_ASR) { coroutineScope {
                    val frameTap = launch(Dispatchers.IO) {
                        try {
                            for (frame in audio.frames) {
                                if (generation != session) return@launch
                                recognitionFrames.send(frame)
                            }
                            recognitionFrames.close()
                        } catch (error: Throwable) {
                            recognitionFrames.close(error)
                            throw error
                        }
                    }
                    var recording: Job? = null
                    val begin = {
                        if (generation == session && recording == null) {
                            beforeCapture()
                            capturing = true
                            recording = launch {
                                try {
                                    audio.record(
                                        onReady = {
                                            sessionEngine?.publishListening(sessionSurface, sessionOwnerId, sttVendor = vendorId, transportMode = transportMode)
                                            update { it.copy(phase = NexoSpeechPhase.LISTENING, progress = "正在聆听，点击完成结束") }
                                        },
                                        onLevel = { level -> update { it.copy(level = level) } },
                                        onWaveform = { waveform -> update { it.copy(waveform = waveform) } },
                                    )
                                } finally {
                                    if (generation == session) releaseCapture()
                                }
                                sessionEngine?.publishTranscribing(sessionSurface, sessionOwnerId)
                                update { it.copy(phase = NexoSpeechPhase.RECOGNIZING, level = 0f, waveform = FloatArray(SpeechInputState.WAVEFORM_SAMPLES), progress = "正在识别") }
                            }
                        }
                        Unit
                    }
                    try {
                        val customStream = recognizeStream
                        val sttProvider = vendorRegistry.createSttProvider(context, config, secrets, localSlotMode)
                        val sttRequest = SttRequest(
                            language = config.language,
                            endpointSilenceMs = endpointSilenceMs,
                            liveStreaming = config.asr.supportsLiveRecognition(),
                        )
                        if (config.asr == AsrProvider.QWEN_REALTIME || config.asr == AsrProvider.DOUBAO || config.asr == AsrProvider.IFLYTEK) {
                            if (customStream != null) {
                                customStream(
                                    config, secrets, recognitionFrames, begin,
                                    { preview -> update { it.copy(preview = preview) } },
                                    { if (generation == session) audio.finish() },
                                    endpointSilenceMs,
                                )
                            } else {
                                sttProvider.transcribeStream(
                                    frames = recognitionFrames,
                                    request = sttRequest,
                                    onReady = begin,
                                    onPreview = { preview -> update { it.copy(preview = preview) } },
                                    onEndpoint = { if (generation == session) audio.finish() },
                                ).text
                            }
                        } else if (config.asr == AsrProvider.LOCAL) {
                            sttProvider.transcribeStream(
                                frames = recognitionFrames,
                                request = sttRequest,
                                onReady = begin,
                                onPreview = { preview -> update { it.copy(preview = preview) } },
                                onEndpoint = { if (generation == session) audio.finish() },
                            ).text
                        } else {
                            begin()
                            val wav = withTimeout(65_000) { collectSpeechAudio(recognitionFrames) }
                            sttProvider.transcribeFile(wav, sttRequest) { progress ->
                                update { it.copy(phase = NexoSpeechPhase.RECOGNIZING, progress = progress) }
                            }.text
                        }
                    } finally {
                        audio.cancel()
                        frameTap.cancel()
                        recognitionFrames.cancel()
                        recording?.cancel()
                    }
                }.also { captured ->
                    if (captured.isBlank()) throw SpeechFailure(SpeechErrorCode.NO_SPEECH, "没有识别到语音，请重试")
                } }
                if (generation == session) onPreview(text)
                val final = if (config.refineTranscript) measurePhase(RuntimePhase.VOICE_REFINEMENT) {
                    refined(session, true, text)
                } else text
                if (generation == session) {
                    cancel(notifyFinished = false)
                    try {
                        onResult(final)
                    } finally {
                        notifySessionFinishedOnce()
                    }
                }
            } catch (error: Throwable) {
                if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) throw error
                if (generation == session) {
                    val failure = error.speechFailure()
                    AndroidAgentLogger.warn("Nexo speech recognition failed: code=${failure.code} type=${error.javaClass.simpleName}")
                    cancel(notifyFinished = false)
                    mutableState.value = SpeechInputState(
                        error = failure.userMessage,
                        configureAvailable = failure.code == SpeechErrorCode.CONFIGURATION ||
                            failure.code == SpeechErrorCode.CREDENTIALS ||
                            failure.code == SpeechErrorCode.AUTHENTICATION,
                    )
                    sessionEngine?.publishFailed(sessionSurface, sessionOwnerId, failure.code.name, failure.userMessage)
                    notifySessionFinishedOnce()
                }
            } finally {
                if (generation == session) cancel()
            }
        }
    }

    /** 纠错失败不影响交付；只有纠错仍属于当前会话时才展示进度。 */
    private suspend fun refined(session: Long, refineTranscript: Boolean, text: String): String {
        if (!refineTranscript || generation != session) return text
        mutableState.value = mutableState.value.copy(
            phase = NexoSpeechPhase.RECOGNIZING, preview = text, progress = "正在校对", level = 0f,
        )
        return finishSpeechTranscript(text, enabled = true, refine = refiner::refine)
    }

    fun finish() {
        if (!mutableState.value.active || finishRequested) return
        finishRequested = true
        if (mutableState.value.phase == NexoSpeechPhase.STARTING) { cancel(); return }
        recorder?.finish()
        sessionEngine?.publishTranscribing(sessionSurface, sessionOwnerId)
        mutableState.value = mutableState.value.copy(phase = NexoSpeechPhase.RECOGNIZING, progress = "正在识别", level = 0f)
    }

    fun cancel() = cancel(notifyFinished = true)

    private fun cancel(notifyFinished: Boolean) {
        val wasActive = mutableState.value.active || job != null || recorder != null || lease != null
        generation++
        finishRequested = false
        val oldRecorder = recorder; recorder = null
        val oldJob = job; job = null
        val oldLease = lease; lease = null
        try {
            runCatching { oldRecorder?.cancel() }
            runCatching { releaseCapture() }
            oldJob?.cancel()
        } finally {
            runCatching { oldLease?.close() }
            mutableState.value = SpeechInputState()
            if (wasActive) sessionEngine?.publishCompleted(sessionSurface, sessionOwnerId)
            if (notifyFinished) notifySessionFinishedOnce()
        }
    }

    private fun notifySessionFinishedOnce() {
        if (sessionFinishedNotified) return
        sessionFinishedNotified = true
        runCatching { onSessionFinished() }
    }

    private fun releaseCapture() {
        if (!capturing) return
        capturing = false
        afterCapture()
    }
}
