package io.github.mangi.nexo.agent.voice

import io.github.zhh_lgtm.nexo.voice.SpeechSegmentFade
import io.github.zhh_lgtm.nexo.metrics.RuntimePhase
import io.github.zhh_lgtm.nexo.metrics.RuntimePhaseOutcome
import io.github.zhh_lgtm.nexo.voice.BARGE_IN_FADE_MS
import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider as SettingsTtsProvider
import io.github.zhh_lgtm.nexo.kernel.api.VoiceSessionSurface
import io.github.zhh_lgtm.nexo.kernel.api.VoiceTransportMode
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.coroutineScope

data class SpeechPlaybackState(val messageId: String? = null, val loading: Boolean = false, val error: String? = null)

class SpeechPlaybackController(
    private val loadSettings: suspend () -> SpeechSettings,
    private val resolveCredentials: suspend (SpeechSettings, SpeechCredentials?) -> SpeechCredentials,
    private val startTimer: (RuntimePhase, String?) -> (RuntimePhaseOutcome) -> Unit,
    private val failureOutcome: (Throwable) -> RuntimePhaseOutcome,
    private val context: Context,
    private val scope: CoroutineScope,
    private val beforePlayback: suspend () -> Unit,
    private val interruptOnScreenOff: Boolean,
    private val afterPlayback: () -> Unit,
    private val synthesize: suspend (SpeechSettings, SpeechCredentials, String, (ByteArray) -> Unit) -> Unit,
    /** 整篇单会话流式合成；为 null 时只用逐段请求。 */
    private val streamSynthesize: (suspend (SpeechSettings, SpeechCredentials, List<String>, (ByteArray) -> Unit) -> Unit)?,
    private val createOutput: () -> SpeechAudioOutput,
    private val duplexAudioGroup: Any?,
    private val vendorRegistry: SpeechVendorRegistry,
    private val sessionEngine: VoiceSessionEngine?,
    private val sessionSurface: VoiceSessionSurface,
    private val sessionOwnerId: String,
) {
    private val mutableState = MutableStateFlow(SpeechPlaybackState())
    val state = mutableState.asStateFlow()
    private var job: Job? = null
    @Volatile private var generation = 0L
    private var output: SpeechAudioOutput? = null
    private var lease: SpeechAudioLease? = null
    private var playbackActive = false
    private var cleanupGeneration = 0L
    private var reply: ReplyStream? = null

    private class ReplyStream(val runId: String, val settings: SpeechSettings, val credentials: SpeechCredentials?) {
        val segmenter = StreamingSpeechSegmenter()
        val chunks = Channel<String>(Channel.UNLIMITED)
        val received = StringBuilder()
        var finished = false
    }

    fun beginReply(runId: String, settings: SpeechSettings, credentials: SpeechCredentials? = null) {
        stop()
        val stream = ReplyStream(runId, settings, credentials)
        reply = stream
    }

    fun appendReply(runId: String, delta: String) {
        val stream = reply?.takeIf { it.runId == runId && !it.finished } ?: return
        if (stream.received.length + delta.length > 30_000) {
            stop()
            mutableState.value = SpeechPlaybackState(error = "正文过长，请选择较短的回答朗读")
            return
        }
        stream.received.append(delta)
        enqueueReply(stream, stream.segmenter.append(delta))
    }

    fun finishReply(runId: String, content: String) {
        val stream = reply?.takeIf { it.runId == runId && !it.finished } ?: return
        val received = stream.received.toString()
        val overlap = speechReplyOverlap(received, content)
        if (overlap > 0 || received.isEmpty()) {
            appendReply(runId, content.substring(overlap))
        } else {
            val commonPrefix = received.commonPrefixWith(content).length
            val alreadyConsumed = minOf(commonPrefix, stream.segmenter.consumedLength)
            stream.segmenter.discardPending()
            appendReply(runId, content.substring(alreadyConsumed))
        }
        if (reply !== stream) return
        enqueueReply(stream, stream.segmenter.finish())
        stream.finished = true
        stream.chunks.close()
        if (state.value.messageId == null) reply = null
    }

    private fun enqueueReply(stream: ReplyStream, segments: List<String>) {
        if (segments.isEmpty()) return
        segments.forEach { stream.chunks.trySend(it) }
        if (state.value.messageId == null) {
            startPlayback(stream.runId, "", stream.settings, stream.credentials, stream.runId, stream)
        }
    }

    fun cancelReply() {
        if (reply != null) stop()
    }

    fun speak(messageId: String, text: String, settings: SpeechSettings? = null, credentials: SpeechCredentials? = null, runId: String? = null) {
        stop()
        startPlayback(messageId, text, settings, credentials, runId, null)
    }

    private fun startPlayback(messageId: String, text: String, settings: SpeechSettings?, credentials: SpeechCredentials?, runId: String?, stream: ReplyStream?) {
        val session = generation
        mutableState.value = SpeechPlaybackState(messageId, loading = true)
        job = scope.launch(Dispatchers.Main.immediate) {
            val playbackTiming = startTimer(RuntimePhase.VOICE_PLAYBACK, runId)
            val firstAudio = startTimer(RuntimePhase.VOICE_FIRST_AUDIO, runId)
            try {
                lease = SpeechAudioLease(
                    context = context,
                    interruptOnScreenOff = interruptOnScreenOff,
                    duplexGroup = duplexAudioGroup,
                    interruptOnBecomingNoisy = true,
                    voiceCommunication = duplexAudioGroup != null,
                    onDuckChanged = { ducked -> output?.setDucked(ducked) },
                ) { stop() }.also { it.acquire(playback = false) }
                val config = settings ?: loadSettings()
                val vendorId = vendorRegistry.vendorIdFor(config.tts)
                val transportMode = if (config.tts == SettingsTtsProvider.LOCAL) VoiceTransportMode.LOCAL_MODEL else VoiceTransportMode.ONLINE
                sessionEngine?.publishStarting(sessionSurface, sessionOwnerId, transportMode, ttsVendor = vendorId, turnId = runId ?: messageId)
                val secrets = resolveCredentials(config, credentials)
                validateSpeechSettings(config, secrets, synthesis = true)
                val readable = if (stream == null) withContext(Dispatchers.Default) { SpeechText.readable(text) } else ""
                if (stream == null && readable.isBlank()) throw SpeechFailure(SpeechErrorCode.NO_SPEECH, "这条消息没有可朗读的正文")
                if (readable.length > 30_000) throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "正文过长，请选择较短的回答朗读")
                // Android 15+ 的后台音频焦点要求服务已经成功进入前台，而不是仅发出启动 Intent。
                // 在等待之前登记清理责任：失败、停止和宿主取消也必须释放正在启动的服务。
                playbackActive = true
                beforePlayback()
                currentCoroutineContext().ensureActive()
                lease?.requestPlaybackFocus()
                val player = createOutput()
                if (lease?.isDucked == true) player.setDucked(true)
                output = player
                playChunks(config, secrets, SpeechText.chunks(readable), player, stream?.chunks) {
                    firstAudio(RuntimePhaseOutcome.SUCCESS)
                    if (session == generation) sessionEngine?.publishSpeaking(sessionSurface, sessionOwnerId, ttsVendor = vendorId, transportMode = transportMode, turnId = runId ?: messageId)
                    scope.launch(Dispatchers.Main.immediate) {
                        if (session == generation) mutableState.value = SpeechPlaybackState(messageId)
                    }
                }
                player.finish()
                withTimeout(180_000) { while (!player.drained()) delay(20) }
                playbackTiming(RuntimePhaseOutcome.SUCCESS)
                if (session == generation) stop()
            } catch (error: Throwable) {
                val outcome = failureOutcome(error)
                firstAudio(outcome)
                playbackTiming(outcome)
                if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) throw error
                if (session == generation) {
                    val failure = error.speechFailure()
                    AndroidAgentLogger.warn("Nexo speech playback failed: code=${failure.code} type=${error.javaClass.simpleName}")
                    stop()
                    mutableState.value = SpeechPlaybackState(error = failure.userMessage)
                    sessionEngine?.publishFailed(sessionSurface, sessionOwnerId, failure.code.name, failure.userMessage)
                }
            } finally {
                if (session == generation) stop()
            }
        }
    }

    /**
     * 合成按网络速度下载，播放按实时速度写入音轨，两者经队列解耦。若在合成回调里直接写音轨，
     * 读流会被播放节奏拖住，服务端也会长时间等待客户端读取。
     *
     * 优先把整篇放进一个流式合成会话，音频是一条连续的流，整体只在首尾淡入淡出。
     * 流式会话在出声前失败（例如账号未开通实时模型、自定义地址不支持 WebSocket）时，
     * 回落到逐段请求：最多领先播放 [PREFETCH_CHUNKS] 段，接缝处由 [SpeechSegmentFade] 淡入淡出。
     * 已经出声后再失败则直接报错，不从头重读。
     */
    private suspend fun playChunks(
        config: SpeechSettings,
        secrets: SpeechCredentials,
        chunks: List<String>,
        player: SpeechAudioOutput,
        incoming: Channel<String>? = null,
        onFirstAudio: () -> Unit,
    ) = coroutineScope {
        val queueLock = Object()
        var queuedAudioBytes = 0L
        val queue = Channel<SpeechQueueItem>(Channel.UNLIMITED, onUndeliveredElement = { item ->
            if (item is SpeechQueueItem.Audio) synchronized(queueLock) {
                queuedAudioBytes -= item.queuedBytes
                queueLock.notifyAll()
            }
        })
        val ahead = Semaphore(PREFETCH_CHUNKS)
        lateinit var producerJob: Job
        fun enqueueAudio(bytes: ByteArray) {
            val size = bytes.size.toLong()
            if (size == 0L) return
            if (size > MAX_QUEUED_AUDIO_BYTES) {
                throw SpeechFailure(SpeechErrorCode.BACKPRESSURE, "单个语音块超过播放缓冲限制")
            }
            synchronized(queueLock) {
                while (queuedAudioBytes + size > MAX_QUEUED_AUDIO_BYTES) {
                    producerJob.ensureActive()
                    queueLock.wait(QUEUE_CAPACITY_WAIT_MS)
                }
                producerJob.ensureActive()
                queuedAudioBytes += size
            }
            val sent = queue.trySend(SpeechQueueItem.Audio(bytes, size))
            if (sent.isFailure) {
                synchronized(queueLock) {
                    queuedAudioBytes -= size
                    queueLock.notifyAll()
                }
                sent.exceptionOrNull()?.let { throw it }
                throw SpeechFailure(SpeechErrorCode.BACKPRESSURE, "语音播放已停止，音频未能入队")
            }
        }
        producerJob = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                var streamed = false
                val stream = streamSynthesize
                if (incoming == null && stream != null && supportsSpeechSession(config.tts)) {
                    try {
                        ahead.acquire()
                        stream(config, secrets, chunks) { bytes ->
                            streamed = true
                            enqueueAudio(bytes)
                        }
                        queue.send(SpeechQueueItem.ChunkEnd)
                        streamed = true
                    } catch (error: Exception) {
                        if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) throw error
                        if (streamed) throw error
                        AndroidAgentLogger.warn("Nexo speech stream unavailable, using segments: code=${error.speechFailure().code}")
                        ahead.release()
                    }
                }
                if (!streamed) {
                    suspend fun synthesizeChunk(chunk: String) {
                        ahead.acquire()
                        synthesize(config, secrets, chunk, ::enqueueAudio)
                        queue.send(SpeechQueueItem.ChunkEnd)
                    }
                    if (incoming != null) {
                        for (chunk in incoming) synthesizeChunk(chunk)
                    } else {
                        for (chunk in chunks) synthesizeChunk(chunk)
                    }
                }
                queue.close()
            } catch (error: Throwable) {
                // 合成超时是 CancellationException，子协程以它结束不会取消父作用域，必须经队列交给播放端。
                queue.close(error)
            }
        }
        producerJob.start()
        try {
            withContext(Dispatchers.IO) {
                var announced = false
                val fade = SpeechSegmentFade()
                // 音轨写满时 write 会休眠重试；可中断才能让宿主取消立即结束这里，随后关闭音轨。
                suspend fun play(bytes: ByteArray) {
                    if (bytes.isNotEmpty()) runInterruptible { player.write(bytes) }
                }
                for (item in queue) when (item) {
                    is SpeechQueueItem.Audio -> {
                        try {
                            if (!announced) { announced = true; onFirstAudio() }
                            play(fade.write(item.bytes))
                        } finally {
                            synchronized(queueLock) {
                                queuedAudioBytes -= item.queuedBytes
                                queueLock.notifyAll()
                            }
                        }
                    }
                    SpeechQueueItem.ChunkEnd -> {
                        play(fade.end())
                        ahead.release()
                    }
                }
            }
        } finally {
            queue.cancel()
        }
    }

    fun stop() {
        reply?.chunks?.cancel()
        reply = null
        val wasActive = mutableState.value.messageId != null || mutableState.value.loading || job != null || playbackActive || output != null || lease != null
        generation++
        cleanupGeneration++
        val player = output
        output = null
        val oldLease = lease
        lease = null
        val stopPlayback = playbackActive
        playbackActive = false
        job?.cancel(); job = null
        if (player != null) runCatching { player.close() }
        finishStop(oldLease, stopPlayback)
        mutableState.value = SpeechPlaybackState()
        if (wasActive) sessionEngine?.publishCompleted(sessionSurface, sessionOwnerId)
    }

    /**
     * 打断朗读：先把音轨音量在 [fadeMs] 内收到 0 再释放，听感上是“立刻停下”而不是硬切的爆音。
     * 合成、播放与音频焦点在同一处收尾，调用后状态必然回到空闲，可安全地紧接着启动识别。
     */
    suspend fun stopSmoothly(fadeMs: Int = BARGE_IN_FADE_MS) {
        reply?.chunks?.cancel()
        reply = null
        generation++
        val cleanup = ++cleanupGeneration
        val player = output
        output = null
        val oldLease = lease
        lease = null
        val stopPlayback = playbackActive
        job?.cancel(); job = null
        sessionEngine?.publishStopping(sessionSurface, sessionOwnerId)
        // Let a replacement playback take over the shared foreground claim while the old track fades.
        // Close the old audio lease now so user input can acquire the duplex group immediately.
        runCatching { oldLease?.close() }
        try {
            if (player != null) {
                val fade = fadeMs.coerceIn(0, MAX_FADE_MS)
                if (fade > 0) {
                    try {
                        runInterruptible(Dispatchers.IO) { player.fadeOut(fade) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        AndroidAgentLogger.warn("Speech fade failed: type=${error.javaClass.simpleName}")
                    }
                }
            }
        } finally {
            // Timeout/cancellation must never strand an AudioTrack, focus request, or foreground service.
            withContext(NonCancellable) {
                if (player != null) runCatching { player.close() }
                if (cleanup == cleanupGeneration) {
                    if (stopPlayback && playbackActive) {
                        playbackActive = false
                        runCatching { afterPlayback() }
                    }
                    mutableState.value = SpeechPlaybackState()
                    sessionEngine?.publishCompleted(sessionSurface, sessionOwnerId)
                }
            }
        }
    }

    private fun finishStop(ownedLease: SpeechAudioLease?, ownedPlayback: Boolean) {
        runCatching { ownedLease?.close() }
        if (ownedPlayback) {
            playbackActive = false
            runCatching { afterPlayback() }
        }
    }

    private companion object {
        /** 淡出只服务于打断；再长就不像打断了。 */
        const val MAX_FADE_MS = 400
    }
}

private sealed interface SpeechQueueItem {
    class Audio(val bytes: ByteArray, val queuedBytes: Long) : SpeechQueueItem
    data object ChunkEnd : SpeechQueueItem
}

private const val PREFETCH_CHUNKS = 2
private const val MAX_QUEUED_AUDIO_BYTES = 1L * 1024 * 1024
private const val QUEUE_CAPACITY_WAIT_MS = 20L
