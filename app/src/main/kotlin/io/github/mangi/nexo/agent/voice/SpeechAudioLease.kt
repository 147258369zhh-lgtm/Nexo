package io.github.mangi.nexo.agent.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import java.io.Closeable
import kotlinx.coroutines.CancellationException

/** Process-local audio owners; only the same explicitly paired duplex session may coexist. */
/**
 * [interruptOnScreenOff] 为 false 时锁屏不打断：聊天朗读需要在锁屏和后台继续，
 * 录音与助手浮窗仍随熄屏结束。
 */
internal class SpeechAudioLease(
    private val context: Context,
    private val interruptOnScreenOff: Boolean = true,
    private val duplexGroup: Any? = null,
    private val interruptOnBecomingNoisy: Boolean = true,
    private val voiceCommunication: Boolean = false,
    private val onDuckChanged: (Boolean) -> Unit = {},
    private val interrupt: () -> Unit,
) : Closeable {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(AudioManager::class.java)
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        handleAudioFocusChange(change)
    }
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(
                    if (voiceCommunication) AudioAttributes.USAGE_VOICE_COMMUNICATION
                    else AudioAttributes.USAGE_ASSISTANT,
                )
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .setOnAudioFocusChangeListener(focusListener, mainHandler)
        .build()
    private var registered = false
    @Volatile private var focused = false
    @Volatile private var closed = false
    @Volatile private var playbackMode = false
    @Volatile private var ducked = false
    internal val isDucked: Boolean get() = ducked
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            if (action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && !interruptOnBecomingNoisy) return
            if (action == Intent.ACTION_SCREEN_OFF && !interruptOnScreenOff) return
            dispatchInterruptOnMain { if (isOwned()) interrupt() }
        }
    }

    fun acquire(
        playback: Boolean,
        beforeFocus: () -> Unit = {},
        requestFocus: Boolean = playback,
    ) {
        val previous = synchronized(this) {
            if (closed) throw CancellationException("Speech audio lease already closed")
            if (playback) playbackMode = true
            synchronized(owners) {
                val conflicting = owners.filter {
                    it !== this && (duplexGroup == null || it.duplexGroup !== duplexGroup)
                }
                owners.removeAll(conflicting.toSet())
                owners.add(this)
                mutableOccupied.value = owners.isNotEmpty()
                conflicting
            }
        }
        try {
            previous.forEach { owner ->
                dispatchInterruptOnMain { owner.interrupt.invoke() }
            }
            val filter = IntentFilter().apply {
                if (interruptOnBecomingNoisy) addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
                if (interruptOnScreenOff) addAction(Intent.ACTION_SCREEN_OFF)
            }
            if (filter.countActions() > 0) {
                synchronized(this) {
                    if (closed) throw CancellationException("Speech audio lease closed during acquire")
                    context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                    registered = true
                }
            }
            if (playback) {
                requestPlaybackFocus(beforeFocus)
            } else if (requestFocus) {
                requestCaptureFocus(beforeFocus)
            }
        } catch (error: Throwable) {
            runCatching { close() }.onFailure { suppressed ->
                if (suppressed !== error) error.addSuppressed(suppressed)
            }
            throw error
        }
    }

    fun requestPlaybackFocus(beforeFocus: () -> Unit = {}) {
        playbackMode = true
        requestFocusInternal(beforeFocus, requireGrant = true)
    }

    fun requestCaptureFocus(beforeFocus: () -> Unit = {}) {
        requestFocusInternal(beforeFocus, requireGrant = false)
    }

    private fun requestFocusInternal(beforeFocus: () -> Unit, requireGrant: Boolean) {
        if (closed || !isOwned()) throw CancellationException("Speech owner replaced")
        beforeFocus()
        synchronized(this) {
            if (closed || !isOwned()) throw CancellationException("Speech owner replaced")
            if (focused) return
            val siblingFocused = duplexGroup != null && synchronized(owners) {
                owners.any { it !== this && it.duplexGroup === duplexGroup && it.focused }
            }
            if (siblingFocused) return
            val granted = manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            focused = granted
            if (!granted && requireGrant) {
                throw SpeechFailure(SpeechErrorCode.AUDIO, "当前无法获得音频焦点，请稍后重试")
            }
        }
    }

    internal fun handleAudioFocusChange(change: Int) {
        val targets = synchronized(owners) {
            if (this !in owners) emptyList()
            else if (duplexGroup == null) listOf(this)
            else owners.filter { it.duplexGroup === duplexGroup }
        }
        if (targets.isEmpty()) return
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                targets.forEach { target ->
                    if (target.playbackMode) {
                        target.ducked = true
                        dispatchInterruptOnMain { if (target.isOwned()) target.onDuckChanged(true) }
                    }
                }
            }
            AudioManager.AUDIOFOCUS_GAIN,
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            -> {
                targets.forEach { target ->
                    if (target.playbackMode && target.ducked) {
                        target.ducked = false
                        dispatchInterruptOnMain { if (target.isOwned()) target.onDuckChanged(false) }
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            -> {
                targets.forEach { target ->
                    dispatchInterruptOnMain { if (target.isOwned()) target.interrupt() }
                }
            }
        }
    }

    private fun dispatchInterruptOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    override fun close() {
        val shouldUnregister: Boolean
        val shouldAbandonFocus: Boolean
        val wasDucked: Boolean
        synchronized(this) {
            if (closed) return
            closed = true
            shouldUnregister = registered
            registered = false
            shouldAbandonFocus = focused
            focused = false
            wasDucked = ducked
            ducked = false
        }
        var failure: Throwable? = null
        fun attempt(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                if (failure == null) failure = error else failure?.addSuppressed(error)
            }
        }
        if (wasDucked && playbackMode) attempt { dispatchInterruptOnMain { onDuckChanged(false) } }
        if (shouldUnregister) attempt { context.unregisterReceiver(receiver) }
        if (shouldAbandonFocus) attempt { manager.abandonAudioFocusRequest(focus) }
        attempt {
            synchronized(owners) {
                owners.remove(this)
                mutableOccupied.value = owners.isNotEmpty()
            }
        }
        failure?.let { throw it }
    }
    private fun isOwned() = !closed && synchronized(owners) { this in owners }

    companion object {
        private val owners = mutableSetOf<SpeechAudioLease>()
        private val mutableOccupied = kotlinx.coroutines.flow.MutableStateFlow(false)
        val occupied: kotlinx.coroutines.flow.StateFlow<Boolean> = mutableOccupied
    }
}
