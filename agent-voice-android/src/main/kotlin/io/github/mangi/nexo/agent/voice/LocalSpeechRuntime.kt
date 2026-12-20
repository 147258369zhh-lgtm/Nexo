package io.github.mangi.nexo.agent.voice

import io.github.zhh_lgtm.nexo.voice.LocalSpeechOperations
import io.github.zhh_lgtm.nexo.voice.SpeechMetricsMeasurement
import io.github.zhh_lgtm.nexo.voice.LocalTtsCacheKey
import io.github.zhh_lgtm.nexo.voice.SpeechEndpointTracker
import io.github.zhh_lgtm.nexo.voice.SpeechTranscriptSegment
import io.github.zhh_lgtm.nexo.voice.SpeechTranscriptAccumulator
import io.github.zhh_lgtm.nexo.voice.LocalSpeechInputBudget
import io.github.zhh_lgtm.nexo.voice.StreamingPcmResampler
import io.github.zhh_lgtm.nexo.voice.speechFrameChannel
import android.content.Context
import android.os.SystemClock
import com.google.mediapipe.tasks.audio.audiotranscriber.AudioTranscriber
import com.google.mediapipe.tasks.audio.texttospeech.SynthesisOptions
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeech
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeechOptions
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import io.github.mangi.nexo.agent.model.LocalVoiceReservation
import io.github.mangi.nexo.agent.model.LocalVoiceSlotMode
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelFormat
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRecord
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalRuntimeBackendPolicy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay

/**
 * MediaPipe-backed local speech adapters. TTS and ASR deliberately stay outside the chat runtime:
 * their `.litertlm` bundles have audio interfaces and cannot be loaded as text LLMs.
 */
object LocalSpeechRuntime {
    private val ttsMutex = Mutex()
    private val asrMutex = Mutex()
    private val operations = LocalSpeechOperations()
    private val releaseScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val idleJobs = mutableMapOf<LocalSpeechKind, Job>()
    @Volatile private var tts: CachedTts? = null
    @Volatile private var asr: CachedAsr? = null
    private val mutableStates = MutableStateFlow<Map<LocalSpeechKind, LocalSpeechRuntimeSnapshot>>(emptyMap())
    val states: StateFlow<Map<LocalSpeechKind, LocalSpeechRuntimeSnapshot>> = mutableStates.asStateFlow()
    @Volatile private var appContext: Context? = null
    @Volatile private var defaultSlotMode: LocalVoiceSlotMode = LocalVoiceSlotMode.COOPERATIVE

    @Volatile private lateinit var crashGuard: io.github.zhh_lgtm.nexo.voice.SpeechCrashGuard

    @Volatile private lateinit var host: LocalSpeechHost
    internal val arbiter get() = host.arbiter

    /** Binding is cheap. The host defers catalog I/O to initialize on a background thread. */
    @Synchronized
    fun bindHost(value: LocalSpeechHost) {
        check(!::host.isInitialized || host === value) { "Local speech host already bound" }
        host = value
    }

    @Synchronized
    fun initialize(context: Context) {
        if (appContext !== context.applicationContext || !::crashGuard.isInitialized) {
            crashGuard = speechCrashGuard(context, host.applicationVersion)
        }
        host.initialize(context)
        appContext = context.applicationContext
    }

    fun setDefaultSlotMode(mode: LocalVoiceSlotMode) { defaultSlotMode = mode }
    fun currentSlotMode(): LocalVoiceSlotMode = defaultSlotMode

    private fun voiceOwnerId(kind: LocalSpeechKind, recordId: String): String =
        "local-speech:${kind.name.lowercase()}:$recordId"

    suspend fun reserveSlot(
        kind: LocalSpeechKind,
        recordId: String,
        slotMode: LocalVoiceSlotMode = defaultSlotMode,
    ): LocalVoiceReservation {
        val ramBytes = host.record(recordId)?.sizeBytes ?: 0L
        return host.arbiter.reserveVoice(voiceOwnerId(kind, recordId), slotMode, ramBytes)
    }

    suspend fun releaseSlot(kind: LocalSpeechKind, recordId: String) = withContext(NonCancellable) {
        host.arbiter.releaseVoiceByOwner(voiceOwnerId(kind, recordId))
    }

    fun isLocalTtsReady(settings: SpeechSettings): Boolean {
        val context = appContext ?: return false
        val record = host.record(settings.localTtsModelId) ?: return false
        return localSpeechKind(record) == LocalSpeechKind.TTS &&
            supportedArtifact(context, record)
    }

    fun isLocalAsrReady(settings: SpeechSettings): Boolean {
        val context = appContext ?: return false
        val record = host.record(settings.localAsrModelId) ?: return false
        return localSpeechKind(record) == LocalSpeechKind.ASR &&
            supportedArtifact(context, record)
    }

    private fun supportedArtifact(context: Context, record: LocalModelRecord): Boolean {
        val file = host.artifactFile(context, record)
        return record.format == LocalModelFormat.LITERT_LM && file.isFile || record.format == LocalModelFormat.ONNX &&
            runCatching { SpeechModelPackage.inspect(file)?.kind == localSpeechKind(record) }.getOrDefault(false)
    }

    private fun cachedRecordId(kind: LocalSpeechKind) = (if (kind == LocalSpeechKind.TTS) tts?.recordId else asr?.recordId) ?: SherpaSpeechRuntime.recordId(kind)

    /** Releases one speech runtime while keeping its model artifact on disk. */
    suspend fun releaseKind(kind: LocalSpeechKind) = withContext(Dispatchers.Default) {
        val recordIds = (listOfNotNull(cachedRecordId(kind)) + operations.records(kind)).distinct()
        recordIds.forEach { release(it) }
    }

    suspend fun release(recordId: String) = withContext(Dispatchers.Default) {
        val stop = operations.stop(recordId)
        val targets = stop.kinds + listOfNotNull(
            LocalSpeechKind.TTS.takeIf { cachedRecordId(LocalSpeechKind.TTS) == recordId }, LocalSpeechKind.ASR.takeIf { cachedRecordId(LocalSpeechKind.ASR) == recordId })
        targets.forEach { updateState(it, recordId, LocalSpeechRuntimePhase.STOPPING) }
        try {
            withTimeout(5_000) {
                for (kind in targets) {
                    val mutex = if (kind == LocalSpeechKind.TTS) ttsMutex else asrMutex
                    mutex.withLock {
                        releaseOwned(kind, recordId)
                    }
                }
            }
        } catch (failure: TimeoutCancellationException) {
            targets.forEach { updateState(it, recordId, LocalSpeechRuntimePhase.FAILED, message = "停止未完成，正在等待推理退出") }
            throw SpeechFailure(SpeechErrorCode.TIMEOUT, "本地语音停止未完成，请等待当前推理退出")
        } catch (failure: Exception) {
            targets.forEach { updateState(it, recordId, LocalSpeechRuntimePhase.FAILED, message = "模型释放失败，请重试") }
            throw failure
        } finally { stop.close() }
    }

    @Synchronized private fun stoppedState(kind: LocalSpeechKind, recordId: String) {
        val current = mutableStates.value[kind]?.recordId
        if (current == null || current == recordId) updateState(kind, null, LocalSpeechRuntimePhase.STOPPED)
    }

    /** Caller holds the kind mutex. A failure switching A to B must never close A as B. */
    private fun closeCached(kind: LocalSpeechKind, recordId: String) {
        closeMediaPipe(kind, recordId)
        SherpaSpeechRuntime.release(kind, recordId)
    }

    private fun closeMediaPipe(kind: LocalSpeechKind, recordId: String? = null) {
        when (kind) {
            LocalSpeechKind.TTS -> tts?.takeIf { recordId == null || it.recordId == recordId }?.let {
                tts = null
                it.engine.close()
            }
            LocalSpeechKind.ASR -> asr?.takeIf { recordId == null || it.recordId == recordId }?.let {
                asr = null
                it.engine.close()
            }
        }
    }

    /** Detach before JNI teardown. Even a throwing close must relinquish the exclusive slot. */
    internal suspend fun releaseOwned(
        kind: LocalSpeechKind,
        recordId: String,
        close: (LocalSpeechKind, String) -> Unit = ::closeCached,
        stopped: Boolean = true,
    ) {
        var failure: Throwable? = null
        try {
            close(kind, recordId)
        } catch (error: Throwable) {
            failure = error
        } finally {
            try {
                releaseSlot(kind, recordId)
            } catch (error: Throwable) {
                val primary = failure
                if (primary == null) failure = error else primary.addSuppressed(error)
            }
        }
        failure?.let {
            updateState(kind, recordId, LocalSpeechRuntimePhase.FAILED, message = "模型释放失败，请重试")
            throw it
        }
        if (stopped) stoppedState(kind, recordId)
    }

    internal suspend fun <T> operate(
        kind: LocalSpeechKind,
        recordId: String,
        slotMode: LocalVoiceSlotMode = defaultSlotMode,
        close: (LocalSpeechKind, String) -> Unit = ::closeCached,
        cachedId: (LocalSpeechKind) -> String? = ::cachedRecordId,
        block: suspend () -> T,
    ): T = operations.run(recordId, kind) {
        val mutex = if (kind == LocalSpeechKind.TTS) ttsMutex else asrMutex
        mutex.withLock {
            currentCoroutineContext().ensureActive()
            // A rejected or cancelled reservation must never enter native code or orphan
            // the idle timer for the model that is still loaded.
            val previous = cachedId(kind)
            reserveSlot(kind, recordId, slotMode)
            try {
                cancelIdleRelease(kind)
                currentCoroutineContext().ensureActive()
                block().also {
                    currentCoroutineContext().ensureActive()
                    scheduleIdleRelease(kind, recordId)
                }
            } catch (failure: Throwable) {
                val current = mutableStates.value[kind]?.takeIf { it.recordId == recordId }
                val keepWarm = failure is CancellationException && kind == LocalSpeechKind.ASR &&
                    previous == recordId && cachedId(kind) == recordId && !operations.isStopping(recordId)
                if (keepWarm) {
                    updateState(kind, recordId, LocalSpeechRuntimePhase.READY,
                        current?.requestedBackend.orEmpty(), current?.activeBackend.orEmpty())
                    scheduleIdleRelease(kind, recordId)
                } else {
                    try {
                        releaseOwned(kind, recordId, close, stopped = failure is CancellationException)
                    } catch (cleanup: Throwable) {
                        failure.addSuppressed(cleanup)
                    }
                }
                if (failure !is CancellationException) {
                    val record = host.record(recordId)
                    updateState(kind, recordId, LocalSpeechRuntimePhase.FAILED,
                        record?.runtimeSettings?.backend?.name.orEmpty(), current?.activeBackend.orEmpty(),
                        failure.message?.take(180) ?: failure.javaClass.simpleName)
                }
                throw failure
            } finally {
                if (previous != null && previous != recordId) {
                    // Native adapters replace the previous model in place. Its owner key
                    // differs, so the arbiter cannot retire that reservation automatically.
                    if (cachedId(kind) == previous) scheduleIdleRelease(kind, previous)
                    else releaseSlot(kind, previous)
                }
            }
        }
    }

    @Synchronized private fun cancelIdleRelease(kind: LocalSpeechKind) { idleJobs.remove(kind)?.cancel() }

    @Synchronized private fun scheduleIdleRelease(kind: LocalSpeechKind, recordId: String) {
        cancelIdleRelease(kind)
        val minutes = host.record(recordId)?.runtimeSettings?.idleUnloadMinutes?.coerceIn(1, 120) ?: 10
        idleJobs[kind] = releaseScope.launch {
            delay(minutes * 60_000L)
            val mutex = if (kind == LocalSpeechKind.TTS) ttsMutex else asrMutex
            mutex.withLock {
                // A queued request owns the model too. An idle timer must never cancel it.
                if (!operations.isInUse(kind) && cachedRecordId(kind) == recordId) {
                    try {
                        releaseOwned(kind, recordId)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        AndroidAgentLogger.warn("Nexo idle speech release failed kind=$kind type=${failure.javaClass.simpleName}")
                    }
                }
            }
        }
    }

    /** Loads and prewarms the selected local speech model without routing it through chat. */
    suspend fun warmUp(
        settings: SpeechSettings,
        kind: LocalSpeechKind,
        slotMode: LocalVoiceSlotMode = defaultSlotMode,
    ) = withContext(Dispatchers.Default) {
        val context = requireNotNull(appContext) { "本地语音运行时尚未初始化" }
        val id = if (kind == LocalSpeechKind.TTS) settings.localTtsModelId else settings.localAsrModelId
        val record = requireLocal(id, kind)
        operate(kind, record.id, slotMode) {
            if (record.format == LocalModelFormat.ONNX) return@operate onnx(record, kind, manualStart = true) { Unit }
            updateState(kind, record.id, LocalSpeechRuntimePhase.STARTING, record.runtimeSettings.backend.name, message = "正在加载")
            try {
                val cached = when (kind) {
                    LocalSpeechKind.TTS -> ensureTts(context, record, settings).also { tts = it }
                    LocalSpeechKind.ASR -> ensureAsr(context, record).also { asr = it }
                }
                currentCoroutineContext().ensureActive()
                updateState(
                    kind = kind,
                    recordId = record.id,
                    phase = LocalSpeechRuntimePhase.READY,
                    requestedBackend = record.runtimeSettings.backend.name,
                    activeBackend = cached.activeBackend,
                    message = crashGuard.fallbackReason(record, kind, record.runtimeSettings.backend),
                )
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                updateState(
                    kind = kind,
                    recordId = record.id,
                    phase = LocalSpeechRuntimePhase.FAILED,
                    requestedBackend = record.runtimeSettings.backend.name,
                    message = failure.message?.take(180) ?: failure.javaClass.simpleName,
                )
                throw failure
            }
        }
    }

    suspend fun stop(recordId: String) = release(recordId)

    suspend fun <T> whileStopped(recordId: String, block: suspend () -> T): T = operations.stop(recordId).use {
        release(recordId)
        block()
    }

    /** Covers loaded speech models even when the assistant overlay is not alive. */
    fun requestMemoryRelief(level: Int) {
        releaseScope.launch {
            try { releaseForMemory(level) }
            catch (failure: CancellationException) { throw failure }
            catch (failure: Exception) { AndroidAgentLogger.warn("Nexo speech memory release failed: type=${failure.javaClass.simpleName}") }
        }
    }

    fun hasActiveAudio() = operations.isInUse(LocalSpeechKind.ASR) || operations.isInUse(LocalSpeechKind.TTS)

    suspend fun releaseForMemory(level: Int) {
        val targets = LocalVoiceResourcePolicy.releaseTargets(level,
            speaking = operations.isInUse(LocalSpeechKind.TTS), listening = operations.isInUse(LocalSpeechKind.ASR))
        val records = targets.flatMap { kind ->
            listOfNotNull(cachedRecordId(kind)) + operations.records(kind)
        }
        if (records.isEmpty()) return
        records.distinct().forEach {
            try { release(it) }
            catch (failure: CancellationException) { throw failure }
            catch (failure: Exception) {
                AndroidAgentLogger.warn("Nexo speech memory release failed: type=${failure.javaClass.simpleName}")
                throw failure
            }
        }
    }

    suspend fun releaseRecognitionForPrimaryModel() {
        (listOfNotNull(cachedRecordId(LocalSpeechKind.ASR)) + operations.records(LocalSpeechKind.ASR)).distinct().forEach { release(it) }
    }

    suspend fun synthesize(
        settings: SpeechSettings,
        text: String,
        onAudio: (ByteArray) -> Unit,
        slotMode: LocalVoiceSlotMode = defaultSlotMode,
    ) = measured(settings.localTtsModelId, LocalSpeechKind.TTS) { meter ->
        synthesizeNative(settings, text, slotMode) { bytes -> meter.output(bytes); onAudio(bytes) }
    }

    private suspend fun synthesizeNative(
        settings: SpeechSettings,
        text: String,
        slotMode: LocalVoiceSlotMode,
        onAudio: (ByteArray) -> Unit,
    ) = withContext(Dispatchers.Default) {
        val context = requireNotNull(appContext) { "本地语音运行时尚未初始化" }
        val record = requireLocal(settings.localTtsModelId, LocalSpeechKind.TTS)
        operate(LocalSpeechKind.TTS, record.id, slotMode) {
            if (record.format == LocalModelFormat.ONNX) return@operate onnx(record, LocalSpeechKind.TTS) { SherpaSpeechRuntime.synthesize(settings, text, onAudio) }
            val engine = ensureTts(context, record, settings).also { tts = it }
            val options = SynthesisOptions(settings.localTtsVoiceId.ifBlank { null }, settings.localTtsLocale.ifBlank { null })
            var resampler: StreamingPcmResampler? = null
            var sourceRate = 0
            var outputBytes = 0L
            val attempt = crashGuard.beginAttempt(
                record, LocalSpeechKind.TTS, LocalRuntimeBackendPolicy.valueOf(engine.activeBackend), "tts-synthesize",
            )
            try {
                engine.engine.synthesizeStream(text, options).collect { chunk ->
                    currentCoroutineContext().ensureActive()
                    attempt.phase("tts-stream")
                    require(chunk.sampleRateHz in 8_000..192_000) { "语音模型返回了无效采样率" }
                    if (resampler == null || sourceRate != chunk.sampleRateHz) {
                        sourceRate = chunk.sampleRateHz
                        resampler = StreamingPcmResampler(sourceRate, targetRate = 24_000)
                    }
                    val samples = requireNotNull(resampler).process(chunk.samples)
                    if (samples.isNotEmpty()) {
                        outputBytes += samples.size.toLong() * 2
                        require(outputBytes <= 60L * 1024 * 1024) { "合成音频超过安全上限" }
                        onAudio(floatPcmToPcm16(samples))
                    }
                }
                require(outputBytes > 0) { "语音模型没有生成音频" }
                attempt.completed()
                updateState(
                    LocalSpeechKind.TTS, record.id, LocalSpeechRuntimePhase.READY,
                    record.runtimeSettings.backend.name, engine.activeBackend,
                )
            } catch (failure: Throwable) {
                attempt.failed()
                updateState(
                    LocalSpeechKind.TTS, record.id, LocalSpeechRuntimePhase.FAILED,
                    record.runtimeSettings.backend.name, engine.activeBackend,
                    failure.message?.take(180) ?: failure.javaClass.simpleName,
                )
                throw failure
            }
        }
    }

    /** Returns the voices exposed by the installed TTS bundle rather than guessing from its file name. */
    suspend fun listVoices(settings: SpeechSettings): List<LocalSpeechVoiceInfo> = withContext(Dispatchers.Default) {
        val context = requireNotNull(appContext) { "本地语音运行时尚未初始化" }
        val record = requireLocal(settings.localTtsModelId, LocalSpeechKind.TTS)
        operate(LocalSpeechKind.TTS, record.id) {
            if (record.format == LocalModelFormat.ONNX) return@operate onnx(record, LocalSpeechKind.TTS) { SherpaSpeechRuntime.voices() }
            val engine = ensureTts(context, record, settings).also { tts = it }
            engine.engine.listVoices().map { voice ->
                LocalSpeechVoiceInfo(
                    id = voice.voiceId,
                    displayName = voice.displayName.ifBlank { voice.voiceId },
                    locale = voice.locale,
                    sampleRateHz = voice.sampleRateHz,
                    downloaded = voice.isDownloaded,
                )
            }
        }
    }

    suspend fun transcribe(
        settings: SpeechSettings,
        pcm16: ByteArray,
        onProgress: (String) -> Unit = {},
        slotMode: LocalVoiceSlotMode = defaultSlotMode,
    ): String = measured(settings.localAsrModelId, LocalSpeechKind.ASR) { meter ->
        meter.input(pcm16)
        transcribeNative(settings, pcm16, slotMode) { text -> if (text.isNotBlank()) meter.result(); onProgress(text) }
    }

    private suspend fun transcribeNative(
        settings: SpeechSettings,
        pcm16: ByteArray,
        slotMode: LocalVoiceSlotMode,
        onProgress: (String) -> Unit = {},
    ): String = withContext(Dispatchers.Default) {
        if (pcm16.size < 2) throw SpeechFailure(SpeechErrorCode.NO_SPEECH, "没有录到语音，请重试")
        LocalSpeechInputBudget().accept(pcm16)
        val context = requireNotNull(appContext) { "本地语音运行时尚未初始化" }
        val record = requireLocal(settings.localAsrModelId, LocalSpeechKind.ASR)
        operate(LocalSpeechKind.ASR, record.id, slotMode) {
            if (record.format == LocalModelFormat.ONNX) return@operate onnx(record, LocalSpeechKind.ASR) {
                val frames = speechFrameChannel().also { it.trySend(pcm16); it.close() }
                SherpaSpeechRuntime.transcribe(frames, 0, onProgress)
            }
            val engine = ensureAsr(context, record).also { asr = it }
            val samples = pcm16ToFloat(pcm16)
            val chunkSize = 16_000 // one second at the capture sample rate
            var offset = 0
            var latest = ""
            val transcript = SpeechTranscriptAccumulator()
            val attempt = crashGuard.beginAttempt(
                record, LocalSpeechKind.ASR, LocalRuntimeBackendPolicy.valueOf(engine.activeBackend), "asr-transcribe",
            )
            try {
                while (offset < samples.size) {
                    currentCoroutineContext().ensureActive()
                    attempt.phase("asr-stream")
                    val end = minOf(offset + chunkSize, samples.size)
                    val result = engine.engine.transcribe(samples.copyOfRange(offset, end), false)
                    val text = transcript.accept(result.segments().map { segment ->
                        SpeechTranscriptSegment(segment.transcript(), segment.isFinal(), segment.fromTimestampMs(), segment.toTimestampMs())
                    })
                    if (text.isNotBlank()) {
                        latest = text
                        onProgress(text)
                    }
                    offset = end
                }
                currentCoroutineContext().ensureActive()
                val final = transcript.accept(engine.engine.finishStream().segments().map { segment ->
                    SpeechTranscriptSegment(segment.transcript(), segment.isFinal(), segment.fromTimestampMs(), segment.toTimestampMs())
                })
                attempt.completed()
                updateState(
                    LocalSpeechKind.ASR, record.id, LocalSpeechRuntimePhase.READY,
                    record.runtimeSettings.backend.name, engine.activeBackend,
                )
                (final.ifBlank { latest }).trim()
            } catch (failure: Throwable) {
                attempt.failed()
                updateState(
                    LocalSpeechKind.ASR, record.id, LocalSpeechRuntimePhase.FAILED,
                    record.runtimeSettings.backend.name, engine.activeBackend,
                    failure.message?.take(180) ?: failure.javaClass.simpleName,
                )
                throw failure
            }
        }
    }

    /** Streams captured PCM through the transcriber until the input channel closes. */
    suspend fun transcribeStream(
        settings: SpeechSettings,
        frames: ReceiveChannel<ByteArray>,
        endpointSilenceMs: Int,
        onProgress: (String) -> Unit,
        slotMode: LocalVoiceSlotMode = defaultSlotMode,
    ): String = measured(settings.localAsrModelId, LocalSpeechKind.ASR) { meter ->
        transcribeStreamNative(settings, frames, endpointSilenceMs, { text -> if (text.isNotBlank()) meter.result(); onProgress(text) }, meter, slotMode)
    }

    private suspend fun transcribeStreamNative(
        settings: SpeechSettings,
        frames: ReceiveChannel<ByteArray>,
        endpointSilenceMs: Int,
        onProgress: (String) -> Unit,
        meter: SpeechMetricsMeasurement,
        slotMode: LocalVoiceSlotMode,
    ): String = withContext(Dispatchers.Default) {
        val context = requireNotNull(appContext) { "本地语音运行时尚未初始化" }
        val record = requireLocal(settings.localAsrModelId, LocalSpeechKind.ASR)
        operate(LocalSpeechKind.ASR, record.id, slotMode) {
            if (record.format == LocalModelFormat.ONNX) return@operate onnx(record, LocalSpeechKind.ASR) {
                SherpaSpeechRuntime.transcribe(frames, endpointSilenceMs, onProgress, meter::input)
            }
            val engine = ensureAsr(context, record).also { asr = it }
            val startedAt = SystemClock.elapsedRealtime()
            val endpoint = SpeechEndpointTracker(endpointSilenceMs)
            val budget = LocalSpeechInputBudget()
            val transcript = SpeechTranscriptAccumulator()
            var latest = ""
            var acceptedResults = 0L
            var firstResultAtMs: Long? = null
            val attempt = crashGuard.beginAttempt(
                record, LocalSpeechKind.ASR, LocalRuntimeBackendPolicy.valueOf(engine.activeBackend), "asr-stream-start",
            )
            try {
                for (frame in frames) {
                    budget.accept(frame)
                    meter.input(frame)
                    currentCoroutineContext().ensureActive()
                    attempt.phase("asr-stream-frame")
                    endpoint.consume(frame)
                    val result = engine.engine.transcribe(pcm16ToFloat(frame), false)
                    val segments = result.segments().map { segment ->
                        SpeechTranscriptSegment(
                            text = segment.transcript(),
                            isFinal = segment.isFinal(),
                            fromMs = segment.fromTimestampMs(),
                            toMs = segment.toTimestampMs(),
                        )
                    }
                    val text = transcript.accept(segments)
                    if (text.isNotBlank()) {
                        latest = text
                        acceptedResults++
                        if (firstResultAtMs == null) {
                            firstResultAtMs = SystemClock.elapsedRealtime() - startedAt
                        }
                        endpoint.markTranscript()
                        onProgress(latest)
                    }
                }
                currentCoroutineContext().ensureActive()
                val finalResult = engine.engine.finishStream()
                val final = transcript.accept(finalResult.segments().map { segment ->
                    SpeechTranscriptSegment(
                        text = segment.transcript(),
                        isFinal = segment.isFinal(),
                        fromMs = segment.fromTimestampMs(),
                        toMs = segment.toTimestampMs(),
                    )
                }).ifBlank { latest }
                attempt.completed()
                updateState(
                    LocalSpeechKind.ASR, record.id, LocalSpeechRuntimePhase.READY,
                    record.runtimeSettings.backend.name, engine.activeBackend,
                )
                AndroidAgentLogger.info(
                    "Nexo local ASR complete model=${record.id} backend=${engine.activeBackend} " +
                        "frames=${endpoint.frameCount} samples=${endpoint.sampleCount} " +
                        "audioMs=${endpoint.durationMs} voicedFrames=${endpoint.voicedFrameCount} " +
                        "peakRms=${endpoint.peakRms} accepted=${acceptedResults} " +
                        "firstResultMs=${firstResultAtMs ?: -1} finalChars=${final.length} " +
                        "elapsedMs=${SystemClock.elapsedRealtime() - startedAt}",
                )
                final.trim()
            } catch (failure: Throwable) {
                attempt.failed()
                AndroidAgentLogger.warn(
                    "Nexo local ASR failed model=${record.id} backend=${engine.activeBackend} " +
                        "frames=${endpoint.frameCount} samples=${endpoint.sampleCount} " +
                        "audioMs=${endpoint.durationMs} voicedFrames=${endpoint.voicedFrameCount} " +
                        "accepted=${acceptedResults} partialChars=${latest.length} " +
                        "elapsedMs=${SystemClock.elapsedRealtime() - startedAt} " +
                        "type=${failure.javaClass.simpleName} code=${failure.speechFailure().code}",
                )
                updateState(
                    LocalSpeechKind.ASR, record.id, LocalSpeechRuntimePhase.FAILED,
                    record.runtimeSettings.backend.name, engine.activeBackend,
                    failure.message?.take(180) ?: failure.javaClass.simpleName,
                )
                throw failure
            }
        }
    }

    private suspend fun ensureTts(context: Context, record: LocalModelRecord, settings: SpeechSettings): CachedTts {
        SherpaSpeechRuntime.release(LocalSpeechKind.TTS)
        val requested = record.runtimeSettings.backend
        val cached = tts
        val key = LocalTtsCacheKey(record.id, requested, settings.localTtsRate.coerceIn(0.5f, 2f),
            settings.localTtsVoiceId, settings.localTtsLocale)
        if (cached != null && cached.key == key) return cached
        closeMediaPipe(LocalSpeechKind.TTS)
        return createTts(context, record, settings)
    }

    private suspend fun ensureAsr(context: Context, record: LocalModelRecord): CachedAsr {
        SherpaSpeechRuntime.release(LocalSpeechKind.ASR)
        val requested = record.runtimeSettings.backend
        val cached = asr
        if (cached != null && cached.recordId == record.id && cached.requestedBackend == requested) return cached
        closeMediaPipe(LocalSpeechKind.ASR)
        return createAsr(context, record)
    }

    private suspend fun createTts(
        context: Context,
        record: LocalModelRecord,
        settings: SpeechSettings,
    ): CachedTts {
        val file = host.artifactFile(context, record)
        if (!file.isFile) throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "本地播报模型文件不存在，请重新下载")
        val requested = record.runtimeSettings.backend
        val safe = crashGuard.safePolicy(record, LocalSpeechKind.TTS, requested)
        val delegates = speechDelegates(safe)
        var last: Throwable? = null
        for (delegate in delegates) {
            currentCoroutineContext().ensureActive()
            var created: TextToSpeech? = null
            val attempt = crashGuard.beginAttempt(
                record, LocalSpeechKind.TTS, LocalRuntimeBackendPolicy.valueOf(delegate.name), "tts-load-${delegate.name}",
            )
            try {
                val base = BaseOptions.builder()
                    .setModelAssetPath(file.absolutePath)
                    .setDelegate(delegate)
                    .build()
                val options = TextToSpeechOptions(
                    base,
                    settings.localTtsVoiceId.ifBlank { null },
                    settings.localTtsLocale.ifBlank { null },
                    settings.localTtsRate.coerceIn(0.5f, 2f),
                    0,
                    context.cacheDir.resolve("local-speech-tts").apply { mkdirs() }.absolutePath,
                )
                val engine = TextToSpeech.create(options)
                created = engine
                currentCoroutineContext().ensureActive()
                attempt.completed()
                return CachedTts(
                    recordId = record.id,
                    requestedBackend = requested,
                    activeBackend = delegate.name,
                    speakingRate = settings.localTtsRate.coerceIn(0.5f, 2f),
                    voiceId = settings.localTtsVoiceId,
                    locale = settings.localTtsLocale,
                    engine = engine,
                )
            } catch (failure: Throwable) {
                runCatching { created?.close() }
                attempt.failed()
                if (failure is CancellationException) throw failure
                last = failure
            }
        }
        throw SpeechFailure(SpeechErrorCode.AUDIO, "本地播报模型启动失败：${last?.message.orEmpty().take(160)}")
    }

    private suspend fun createAsr(context: Context, record: LocalModelRecord): CachedAsr {
        val file = host.artifactFile(context, record)
        if (!file.isFile) throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "本地识别模型文件不存在，请重新下载")
        val requested = record.runtimeSettings.backend
        val safe = crashGuard.safePolicy(record, LocalSpeechKind.ASR, requested)
        val delegates = speechDelegates(safe)
        var last: Throwable? = null
        for (delegate in delegates) {
            currentCoroutineContext().ensureActive()
            var created: AudioTranscriber? = null
            val attempt = crashGuard.beginAttempt(
                record, LocalSpeechKind.ASR, LocalRuntimeBackendPolicy.valueOf(delegate.name), "asr-load-${delegate.name}",
            )
            try {
                val base = BaseOptions.builder()
                    .setModelAssetPath(file.absolutePath)
                    .setDelegate(delegate)
                    .build()
                val options = AudioTranscriber.AudioTranscriberOptions.builder()
                    .setBaseOptions(base)
                    .setSampleRateHz(SpeechRecorder.RATE)
                    .setEnableInterimResults(true)
                    .setModelArchitecture(AudioTranscriber.ModelArchitecture.AUTO)
                    .setCacheDir(context.cacheDir.resolve("local-speech-asr").apply { mkdirs() }.absolutePath)
                    .build()
                val transcriber = AudioTranscriber.createFromOptions(context, options)
                created = transcriber
                transcriber.prewarm()
                currentCoroutineContext().ensureActive()
                attempt.completed()
                return CachedAsr(record.id, requested, delegate.name, transcriber)
            } catch (failure: Throwable) {
                runCatching { created?.close() }
                attempt.failed()
                if (failure is CancellationException) throw failure
                last = failure
            }
        }
        throw SpeechFailure(SpeechErrorCode.AUDIO, "本地识别模型启动失败：${last?.message.orEmpty().take(160)}")
    }

    private fun requireLocal(recordId: String, kind: LocalSpeechKind): LocalModelRecord {
        if (recordId.isBlank()) throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "请先选择本地${kind.label}模型")
        val record = host.record(recordId)
            ?: throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "所选本地${kind.label}模型已移除")
        if (localSpeechKind(record) != kind) throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "所选模型不是${kind.label}模型")
        if (record.format !in setOf(LocalModelFormat.LITERT_LM, LocalModelFormat.ONNX)) {
            throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "请选择完整的 LiteRT-LM 或 ONNX 语音包")
        }
        return record
    }

    private suspend fun <T> onnx(record: LocalModelRecord, kind: LocalSpeechKind, manualStart: Boolean = false, action: suspend () -> T): T {
        val context = requireNotNull(appContext)
        val spec = SpeechModelPackage.inspect(host.artifactFile(context, record))
            ?: throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "ONNX 语音模型包不完整")
        require(spec.kind == kind) { "语音模型用途不匹配" }
        val engineId = "sherpa-onnx@2.0.4"
        if (manualStart) crashGuard.confirmRetry(record, kind, engineId)
        else if (crashGuard.hasNativeFailure(record, kind, engineId)) {
            throw SpeechFailure(SpeechErrorCode.AUDIO, "此模型上次发生原生崩溃，已暂停自动运行；可在本地模型中点击启动重试")
        }
        closeMediaPipe(kind)
        val attempt = crashGuard.beginAttempt(record, kind, LocalRuntimeBackendPolicy.CPU,
            "onnx-${kind.name.lowercase()}", engineId = engineId)
        try {
            if (SherpaSpeechRuntime.recordId(kind) != record.id) updateState(kind, record.id, LocalSpeechRuntimePhase.STARTING, record.runtimeSettings.backend.name)
            SherpaSpeechRuntime.warmUp(record, spec)
            currentCoroutineContext().ensureActive()
            return action().also {
                attempt.completed()
                updateState(kind, record.id, LocalSpeechRuntimePhase.READY, record.runtimeSettings.backend.name, "CPU",
                    if (record.runtimeSettings.backend in setOf(LocalRuntimeBackendPolicy.GPU, LocalRuntimeBackendPolicy.NPU)) "此 ONNX 语音包使用 CPU 后端" else null)
            }
        } catch (failure: Throwable) {
            attempt.failed()
            if (failure is CancellationException) throw failure
            updateState(kind, record.id, LocalSpeechRuntimePhase.FAILED, record.runtimeSettings.backend.name, "CPU", failure.message?.take(180))
            throw failure
        }
    }

    private fun speechDelegates(policy: LocalRuntimeBackendPolicy): List<Delegate> = when (policy) {
        LocalRuntimeBackendPolicy.NPU -> listOf(Delegate.NPU, Delegate.GPU, Delegate.CPU)
        LocalRuntimeBackendPolicy.GPU -> listOf(Delegate.GPU, Delegate.CPU)
        LocalRuntimeBackendPolicy.CPU -> listOf(Delegate.CPU)
        LocalRuntimeBackendPolicy.AUTO -> listOf(Delegate.GPU, Delegate.CPU)
    }.distinct()

    private suspend fun <T> measured(modelId: String, kind: LocalSpeechKind, action: suspend (SpeechMetricsMeasurement) -> T): T {
        val meter = SpeechMetricsMeasurement(android.os.SystemClock::elapsedRealtime)
        val cached = cachedRecordId(kind) == modelId
        var success = false
        var code: String? = null
        try { return action(meter).also { success = true; if (kind == LocalSpeechKind.ASR && it is String && it.isNotBlank()) meter.result() } }
        catch (failure: Throwable) { code = if (failure is CancellationException) "CANCELLED" else failure.speechFailure().code.name; throw failure }
        finally {
            synchronized(this) {
                val current = mutableStates.value[kind]
                if (current?.recordId == modelId || current?.recordId == null) {
                    val record = host.record(modelId)
                    val backend = current?.activeBackend?.takeIf(String::isNotBlank)
                        ?: if (record?.format == LocalModelFormat.ONNX) "CPU" else "UNKNOWN"
                    val metrics = meter.finish(modelId, kind, backend,
                        if (record?.format == LocalModelFormat.ONNX) "sherpa-onnx@2.0.4" else "mediapipe-tasks-audio@1.2.2", cached, success, code)
                    val state = current ?: LocalSpeechRuntimeSnapshot(kind, modelId, LocalSpeechRuntimePhase.FAILED, "", backend, null, System.currentTimeMillis())
                    mutableStates.value = mutableStates.value + (kind to state.copy(metrics = metrics))
                }
            }
        }
    }

    @Synchronized private fun updateState(
        kind: LocalSpeechKind,
        recordId: String?,
        phase: LocalSpeechRuntimePhase,
        requestedBackend: String = "",
        activeBackend: String = "",
        message: String? = null,
    ) {
        if (recordId != null && phase in setOf(LocalSpeechRuntimePhase.STARTING, LocalSpeechRuntimePhase.READY) && operations.isStopping(recordId)) return
        mutableStates.value = mutableStates.value.toMutableMap().apply {
            this[kind] = LocalSpeechRuntimeSnapshot(
                kind = kind,
                recordId = recordId,
                phase = phase,
                requestedBackend = requestedBackend,
                activeBackend = activeBackend,
                message = message,
                updatedAt = System.currentTimeMillis(),
                metrics = mutableStates.value[kind]?.metrics?.takeIf { it.modelId == recordId || recordId == null },
            )
        }
    }

    private sealed interface CachedSpeech {
        val recordId: String
        val requestedBackend: LocalRuntimeBackendPolicy
        val activeBackend: String
    }

    private data class CachedTts(
        override val recordId: String,
        override val requestedBackend: LocalRuntimeBackendPolicy,
        override val activeBackend: String,
        val speakingRate: Float,
        val voiceId: String,
        val locale: String,
        val engine: TextToSpeech,
    ) : CachedSpeech {
        val key get() = LocalTtsCacheKey(recordId, requestedBackend, speakingRate, voiceId, locale)
    }

    private data class CachedAsr(
        override val recordId: String,
        override val requestedBackend: LocalRuntimeBackendPolicy,
        override val activeBackend: String,
        val engine: AudioTranscriber,
    ) : CachedSpeech
}

fun localSpeechKind(record: LocalModelRecord): LocalSpeechKind? {
    val input = record.inputModalities.map(String::lowercase).toSet()
    val output = record.outputModalities.map(String::lowercase).toSet()
    return when {
        "audio" in output && "text" in input -> LocalSpeechKind.TTS
        "audio" in input && "text" in output -> LocalSpeechKind.ASR
        else -> null
    }
}

internal fun floatPcmToPcm16(samples: FloatArray): ByteArray {
    val output = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    samples.forEach { sample ->
        val value = (sample.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
        output.putShort(value)
    }
    return output.array()
}

internal fun pcm16ToFloat(bytes: ByteArray): FloatArray {
    val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    return FloatArray(bytes.size / 2) {
        input.short / 32768f
    }
}
