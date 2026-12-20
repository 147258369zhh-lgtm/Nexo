package io.github.mangi.nexo.agent.voice

import io.github.zhh_lgtm.nexo.voice.BargeInMonitor
import io.github.zhh_lgtm.nexo.voice.BargeInMonitorStatus
import io.github.zhh_lgtm.nexo.voice.SpeechAudioCapture
import io.github.zhh_lgtm.nexo.voice.SpeechCaptureHandoff
import io.github.zhh_lgtm.nexo.voice.SpeechPrerollBuffer
import io.github.zhh_lgtm.nexo.voice.VoiceBargeInDetector
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.mangi.nexo.core.AndroidAgentLogger
import kotlin.math.sqrt
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runInterruptible

@SuppressLint("MissingPermission")
class SpeechBargeInMonitor(private val context: Context,
    private val requireEchoCancellation: Boolean = true,
    private val continuousEdges: Boolean = false,
    private val onFailure: (String) -> Unit = {},
    private val conservativeWithoutEcho: Boolean = false,
    private val playbackActive: () -> Boolean = { true },
    private val onPcm: ((ByteArray) -> Unit)? = null,
    private val onPcmSuppressed: () -> Unit = {},
) : BargeInMonitor {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val detector = VoiceBargeInDetector(warmupMs = if (continuousEdges) 400 else 320)
    @Volatile private var record: AudioRecord? = null
    @Volatile private var stopping = false
    private var worker: Thread? = null
    private val handoffLock = Any()
    private var preroll = SpeechPrerollBuffer()
    @Volatile private var handoff: SpeechCaptureHandoff? = null
    @Volatile private var triggered = false
    private val rearmGeneration = AtomicLong()

    fun rearm() { rearmGeneration.incrementAndGet() }

    override fun start(
        onArmed: (BargeInMonitorStatus) -> Unit,
        onLevel: (Float) -> Unit,
        onTriggered: () -> Unit,
    ) {
        if (worker?.isAlive == true) {
            postArmed(onArmed, BargeInMonitorStatus(false, reason = "上一次麦克风尚未退出")); return
        }
        stopping = false
        preroll = SpeechPrerollBuffer(); handoff = null; triggered = false
        val thread = Thread({ run(onArmed, onLevel, onTriggered) }, "NexoSpeechBargeIn")
        thread.isDaemon = true
        worker = thread
        thread.start()
    }

    override fun stop() {
        stopping = true
        // stop 会解除阻塞中的 read，采集线程在 finally 里唯一释放实例。
        runCatching { record?.stop() }
        worker?.interrupt()
    }

    override fun takeSpeechCapture(): SpeechAudioCapture? = synchronized(handoffLock) {
        if (stopping || record == null || worker?.isAlive != true || !triggered || handoff != null) return@synchronized null
        SpeechCaptureHandoff(::stop).also { capture ->
            preroll.drain().forEach(capture::offer)
            handoff = capture
        }
    }

    override suspend fun awaitStopped(timeoutMs: Long) {
        val thread = worker ?: return
        runInterruptible { thread.join(timeoutMs) }
        if (!thread.isAlive && worker === thread) worker = null
    }

    private fun run(
        onArmed: (BargeInMonitorStatus) -> Unit,
        onLevel: (Float) -> Unit,
        onTriggered: () -> Unit,
    ) {
        val acquired = try {
            CAPTURING.tryAcquire(300, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        }
        if (!acquired) {
            if (!stopping) postArmed(onArmed, BargeInMonitorStatus(false, reason = "已有语音检测正在使用麦克风"))
            return
        }
        var commModeEntered = false
        try {
            enterCommunicationMode(context)
            commModeEntered = true
            val audio = createRecord()
            if (audio == null) {
                postArmed(onArmed, BargeInMonitorStatus(canHearUser = false, reason = "麦克风不可用"))
                return
            }
            record = audio
            val attached = mutableListOf<AudioEffect>()
            val names = mutableListOf<String>()
            var frameIndex = 0
            var captureError: Throwable? = null
            try {
                if (stopping) return
                if (audio.state != AudioRecord.STATE_INITIALIZED) {
                    postArmed(onArmed, BargeInMonitorStatus(canHearUser = false, reason = "麦克风初始化失败"))
                    return
                }
                val session = runCatching { audio.audioSessionId }.getOrDefault(0)
                if (session != 0) {
                    attach(runCatching { AcousticEchoCanceler.create(session) }.getOrNull(), "AEC", attached, names)
                    attach(runCatching { NoiseSuppressor.create(session) }.getOrNull(), "NS", attached, names)
                    attach(runCatching { AutomaticGainControl.create(session) }.getOrNull(), "AGC", attached, names)
                }
                // AEC 是自动打断的前提；缺了它宁可只保留手动打断。
                if (requireEchoCancellation && names.none { it == "AEC" } && !conservativeWithoutEcho) {
                    postArmed(
                        onArmed,
                        BargeInMonitorStatus(
                            canHearUser = false,
                            effects = names.joinToString("+"),
                            reason = "设备未提供回声消除",
                        ),
                    )
                    return
                }
                audio.startRecording()
                if (audio.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    postArmed(onArmed, BargeInMonitorStatus(canHearUser = false, reason = "麦克风被占用"))
                    return
                }
                detector.reset(SystemClock.elapsedRealtime())
                postArmed(
                    onArmed,
                    BargeInMonitorStatus(canHearUser = true, effects = names.joinToString("+"),
                        reason = if (requireEchoCancellation && names.none { it == "AEC" }) "设备未提供回声消除，播放时暂停自动打断" else null),
                )
                val frame = ByteArray(FRAME_BYTES)
                var appliedRearm = rearmGeneration.get()
                var playing = playbackActive()
                var triggerDeadline = Long.MAX_VALUE
                while (!stopping) {
                    val count = audio.read(frame, 0, frame.size)
                    if (count <= 0) {
                        if (stopping) break
                        throw IllegalStateException("Microphone capture stopped")
                    }
                    if (count % 2 != 0) throw IllegalStateException("Unaligned microphone PCM")
                    val now = SystemClock.elapsedRealtime()
                    val requestedRearm = rearmGeneration.get()
                    if (continuousEdges && requestedRearm != appliedRearm) {
                        appliedRearm = requestedRearm
                        triggered = false
                        detector.reset(now)
                    }
                    val currentPlayback = playbackActive()
                    val suppressed = conservativeWithoutEcho && currentPlayback && names.none { it == "AEC" }
                    if (suppressed) {
                        onPcmSuppressed()
                        onPcm?.invoke(ByteArray(count))
                    } else {
                        onPcm?.invoke(frame.copyOf(count))
                    }
                    if (!continuousEdges) synchronized(handoffLock) {
                        val bytes = frame.copyOf(count)
                        val capture = handoff
                        if (capture == null) preroll.add(bytes) else capture.offer(bytes)
                    }
                    val rms = rms(frame, count)
                    // 50 帧/秒的电平不必逐帧推给界面，三帧一次足够顺滑。
                    if (frameIndex++ % LEVEL_STRIDE == 0) postLevel(onLevel, rms)
                    if (triggered && !continuousEdges) {
                        if (handoff == null && now >= triggerDeadline) break
                        continue
                    }
                    if (continuousEdges && currentPlayback != playing && !triggered) detector.reset(now)
                    playing = currentPlayback
                    if (suppressed) {
                        triggered = false
                        detector.reset(now)
                    } else if (!triggered && detector.observe(rms, now)) {
                        AndroidAgentLogger.info("Nexo speech barge-in detected: rms=$rms")
                        triggered = true
                        triggerDeadline = now + 1_000
                        val triggerGeneration = appliedRearm
                        mainHandler.post {
                            if (!stopping && (!continuousEdges || triggerGeneration == rearmGeneration.get()) &&
                                !(conservativeWithoutEcho && playbackActive() && names.none { it == "AEC" })) onTriggered()
                        }
                    }
                }
            } catch (failure: Throwable) {
                if (!stopping) captureError = failure
                if (!stopping) mainHandler.post { if (!stopping) onFailure(failure.javaClass.simpleName) }
                AndroidAgentLogger.warnThrottled("nexo_speech_barge_in_failed") {
                    "Nexo speech barge-in monitor failed: type=${failure.javaClass.simpleName}"
                }
            } finally {
                attached.forEach { effect -> runCatching { effect.release() } }
                runCatching { audio.stop() }
                runCatching { audio.release() }
                if (record === audio) record = null
                synchronized(handoffLock) {
                    stopping = true
                    handoff?.sourceClosed(captureError)
                    preroll.drain()
                }
            }
        } finally {
            if (commModeEntered) leaveCommunicationMode(context)
            CAPTURING.release()
        }
    }

    private fun createRecord(): AudioRecord? = runCatching {
        val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) return null
        // VOICE_COMMUNICATION 才会启用通话链路的回声消除；与识别用的 VOICE_RECOGNITION 不同。
        AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minimum, FRAME_BYTES * 4),
        )
    }.getOrNull()

    private fun attach(
        effect: AudioEffect?,
        name: String,
        attached: MutableList<AudioEffect>,
        names: MutableList<String>,
    ) {
        if (effect == null) return
        val enabled = runCatching {
            effect.enabled = true
            effect.enabled
        }.getOrDefault(false)
        if (enabled) {
            attached += effect
            names += name
        } else {
            runCatching { effect.release() }
        }
    }

    private fun postArmed(callback: (BargeInMonitorStatus) -> Unit, status: BargeInMonitorStatus) {
        mainHandler.post { callback(status) }
    }

    private fun postLevel(callback: (Float) -> Unit, rms: Float) {
        // 与录音入口保持同一量纲，面板波形可以直接复用。
        val level = (rms * 8f).coerceIn(0f, 1f)
        mainHandler.post { callback(level) }
    }

    private fun rms(bytes: ByteArray, count: Int): Float {
        var energy = 0.0
        var index = 0
        while (index + 1 < count) {
            val sample = ((bytes[index].toInt() and 0xFF) or (bytes[index + 1].toInt() shl 8)).toShort() / 32768.0
            energy += sample * sample
            index += 2
        }
        val samples = count / 2
        return if (samples == 0) 0f else sqrt(energy / samples).toFloat()
    }

    companion object {
        private val communicationModeLock = Any()
        private var communicationModeDepth = 0
        private var savedAudioMode: Int = AudioManager.MODE_NORMAL
        @Volatile private var communicationModeActive = false

        val isCommunicationCaptureActive: Boolean get() = communicationModeActive

        internal fun enterCommunicationMode(context: Context) {
            synchronized(communicationModeLock) {
                if (communicationModeDepth == 0) {
                    val manager = (context.applicationContext ?: context).getSystemService(AudioManager::class.java)
                    val current = runCatching { manager?.mode }.getOrNull() ?: AudioManager.MODE_NORMAL
                    savedAudioMode = if (current == AudioManager.MODE_IN_COMMUNICATION) AudioManager.MODE_NORMAL else current
                    runCatching { manager?.mode = AudioManager.MODE_IN_COMMUNICATION }
                }
                communicationModeDepth++
                communicationModeActive = true
            }
        }

        internal fun leaveCommunicationMode(context: Context) {
            synchronized(communicationModeLock) {
                if (communicationModeDepth <= 0) return
                communicationModeDepth--
                if (communicationModeDepth == 0) {
                    communicationModeActive = false
                    val manager = (context.applicationContext ?: context).getSystemService(AudioManager::class.java)
                    val restoreTo = if (savedAudioMode == AudioManager.MODE_IN_COMMUNICATION) AudioManager.MODE_NORMAL else savedAudioMode
                    runCatching { manager?.mode = restoreTo }
                    savedAudioMode = AudioManager.MODE_NORMAL
                }
            }
        }

        internal suspend fun awaitCaptureReleased(timeoutMs: Long = 1_200) {
            kotlinx.coroutines.withTimeout(timeoutMs) {
                while (CAPTURING.availablePermits() == 0) kotlinx.coroutines.delay(10)
            }
        }
        private val CAPTURING = Semaphore(1)
        const val RATE = 16_000
        /** 20 ms 一帧，足够分辨句首，又不会让检测延迟明显。 */
        const val FRAME_BYTES = 640
        const val LEVEL_STRIDE = 3
    }
}
