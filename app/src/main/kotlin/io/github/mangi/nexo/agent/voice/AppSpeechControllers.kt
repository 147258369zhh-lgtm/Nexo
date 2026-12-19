package io.github.mangi.nexo.agent.voice

import android.content.Context
import io.github.mangi.nexo.agent.model.LocalVoiceSlotMode
import io.github.mangi.nexo.agent.runtime.RuntimePhaseMetrics
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.zhh_lgtm.nexo.kernel.api.VoiceSessionSurface
import io.github.zhh_lgtm.nexo.metrics.RuntimePhase
import io.github.zhh_lgtm.nexo.voice.SpeechAudioCapture
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.ReceiveChannel

internal fun SpeechInputController(
    context: Context,
    scope: CoroutineScope,
    automaticEndpoint: Boolean = false,
    beforeCapture: () -> Unit = {},
    afterCapture: () -> Unit = {},
    refiner: SpeechTranscriptRefiner = SpeechTranscriptRefiner(context = context),
    createRecorder: () -> SpeechAudioCapture = ::SpeechRecorder,
    duplexAudioGroup: Any? = null,
    recognizeStream: (suspend (
        SpeechSettings,
        SpeechCredentials,
        ReceiveChannel<ByteArray>,
        () -> Unit,
        (String) -> Unit,
        () -> Unit,
        Int,
    ) -> String)? = null,
    onPreview: (String) -> Unit = {},
    measurePhase: suspend (RuntimePhase, suspend () -> String) -> String = { phase, block ->
        RuntimePhaseMetrics.measure(context, phase, block)
    },
    vendorRegistry: SpeechVendorRegistry = SpeechVendorRegistry.shared,
    sessionEngine: VoiceSessionEngine? = null,
    sessionSurface: VoiceSessionSurface = VoiceSessionSurface.CHAT_COMPOSER,
    sessionOwnerId: String = "speech-input-${UUID.randomUUID()}",
    localSlotMode: LocalVoiceSlotMode = LocalVoiceSlotMode.COOPERATIVE,
    onSessionFinished: () -> Unit = {},
    onResult: (String) -> Unit,
): SpeechInputController = SpeechInputController(
    loadSettings = SpeechSettingsRepository::settings,
    resolveCredentials = { settings, supplied -> loadSpeechRecognitionProfile(context, settings, supplied).credentials },
    refineTranscriptText = refiner::refine,
    context = context,
    scope = scope,
    automaticEndpoint = automaticEndpoint,
    beforeCapture = beforeCapture,
    afterCapture = afterCapture,
    createRecorder = createRecorder,
    duplexAudioGroup = duplexAudioGroup,
    recognizeStream = recognizeStream,
    onPreview = onPreview,
    measurePhase = measurePhase,
    vendorRegistry = vendorRegistry,
    sessionEngine = sessionEngine,
    sessionSurface = sessionSurface,
    sessionOwnerId = sessionOwnerId,
    localSlotMode = localSlotMode,
    onSessionFinished = onSessionFinished,
    onResult = onResult,
)

internal fun SpeechPlaybackController(
    context: Context,
    scope: CoroutineScope,
    beforePlayback: suspend () -> Unit = {},
    interruptOnScreenOff: Boolean = true,
    afterPlayback: () -> Unit = {},
    vendorRegistry: SpeechVendorRegistry = SpeechVendorRegistry.shared,
    localSlotMode: LocalVoiceSlotMode = LocalVoiceSlotMode.COOPERATIVE,
    synthesize: suspend (SpeechSettings, SpeechCredentials, String, (ByteArray) -> Unit) -> Unit = { settings, credentials, text, onAudio ->
        vendorRegistry.synthesize(settings, credentials, text, localSlotMode, onAudio)
    },
    /** 整篇单会话流式合成；为 null 时只用逐段请求。 */
    streamSynthesize: (suspend (SpeechSettings, SpeechCredentials, List<String>, (ByteArray) -> Unit) -> Unit)? = { settings, credentials, chunks, onAudio ->
        vendorRegistry.streamSynthesize(settings, credentials, chunks, localSlotMode, onAudio)
    },
    createOutput: () -> SpeechAudioOutput = { SpeechPcmOutput() },
    duplexAudioGroup: Any? = null,
    sessionEngine: VoiceSessionEngine? = null,
    sessionSurface: VoiceSessionSurface = VoiceSessionSurface.READ_ALOUD,
    sessionOwnerId: String = "speech-playback-${UUID.randomUUID()}",
): SpeechPlaybackController = SpeechPlaybackController(
    loadSettings = SpeechSettingsRepository::settings,
    resolveCredentials = { settings, supplied ->
        SpeechCredentialPolicy.resolve(context, settings, supplied ?: SpeechSettingsRepository.credentials(context), synthesis = true)
    },
    startTimer = { phase, runId -> RuntimePhaseMetrics.Timer(context, phase, runId)::finish },
    failureOutcome = RuntimePhaseMetrics::outcome,
    context = context,
    scope = scope,
    beforePlayback = beforePlayback,
    interruptOnScreenOff = interruptOnScreenOff,
    afterPlayback = afterPlayback,
    synthesize = synthesize,
    streamSynthesize = streamSynthesize,
    createOutput = createOutput,
    duplexAudioGroup = duplexAudioGroup,
    vendorRegistry = vendorRegistry,
    sessionEngine = sessionEngine,
    sessionSurface = sessionSurface,
    sessionOwnerId = sessionOwnerId,
)
