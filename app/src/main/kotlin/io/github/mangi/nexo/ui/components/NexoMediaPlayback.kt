package io.github.mangi.nexo.ui.components

import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.delay

internal data class NexoMediaSnapshot(val position: Long, val speed: Float, val muted: Boolean, val play: Boolean)

/** Lazy native playback: historical media does not prepare decoders or keep a polling timer. */
@Stable
internal class NexoMediaPlayback(private val context: Context, private val uri: String, initialDuration: Long?) : MediaPlayback {
    var player by mutableStateOf<ExoPlayer?>(null); private set
    override var playing by mutableStateOf(false); private set
    override var playRequested by mutableStateOf(false); private set
    override var loading by mutableStateOf(false); private set
    override var ready by mutableStateOf(false); private set
    override var seekable by mutableStateOf(false); private set
    var failure by mutableStateOf<String?>(null); private set
    override var duration by mutableLongStateOf(initialDuration?.coerceAtLeast(0L) ?: 0L); private set
    override var position by mutableLongStateOf(0L); private set
    override var buffered by mutableLongStateOf(0L); private set
    override var speed by mutableFloatStateOf(1f); private set
    override var muted by mutableStateOf(false); private set

    fun setPrefetchedDuration(value: Long) {
        if (duration <= 0 && value > 0) duration = value
    }

    fun snapshot(): NexoMediaSnapshot {
        updatePosition()
        return NexoMediaSnapshot(position, speed, muted, playRequested)
    }

    fun restore(state: NexoMediaSnapshot, prepare: Boolean = false) {
        muted = state.muted
        selectSpeed(state.speed)
        player?.volume = if (muted) 0f else 1f
        position = state.position.coerceAtLeast(0)
        val current = player
        if (current != null && current.playbackState != Player.STATE_IDLE && failure == null) {
            current.seekTo(position)
            if (state.play) { NexoMediaFocus.claim(current); current.play() } else current.pause()
        } else if (prepare || state.play) {
            start(autoplay = state.play)
        }
    }

    fun toggle() {
        if (playRequested) pause() else start(autoplay = true)
    }

    private fun start(autoplay: Boolean) {
        try {
            val active = player ?: ExoPlayer.Builder(context).build().also { created ->
                player = created
                created.volume = if (muted) 0f else 1f
                created.setPlaybackSpeed(speed)
                created.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
                created.setHandleAudioBecomingNoisy(true)
                created.addListener(object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) {
                        loading = player.playbackState == Player.STATE_BUFFERING
                        ready = player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_ENDED
                        playRequested = player.playWhenReady && player.playbackState != Player.STATE_ENDED
                        seekable = player.isCurrentMediaItemSeekable
                        playing = player.isPlaying
                        if (player.duration >= 0) duration = player.duration
                        updatePosition()
                    }
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        AndroidAgentLogger.warnThrottled("media_playback_${error.errorCode}") {
                            "Media playback failed: phase=playback code=${error.errorCodeName}"
                        }
                        player?.pause()
                        loading = false; playing = false; playRequested = false
                        failure = "暂时无法播放，可重试或用其他应用打开"
                    }
                })
            }
            if (active.playbackState == Player.STATE_IDLE || failure != null) {
                val startAt = position
                failure = null
                loading = true
                active.setMediaItem(MediaItem.fromUri(uri), startAt)
                active.prepare()
            } else if (active.playbackState == Player.STATE_ENDED && autoplay) active.seekTo(0)
            if (autoplay) { NexoMediaFocus.claim(active); active.play() } else active.pause()
        } catch (error: Exception) {
            AndroidAgentLogger.warnThrottled("media_prepare_${error.safeLogType()}") {
                "Media playback failed: phase=prepare type=${error.safeLogType()}"
            }
            loading = false; playing = false; playRequested = false
            failure = "暂时无法播放，可重试或用其他应用打开"
        }
    }

    override fun seek(value: Long) {
        if (!seekable || duration <= 0) return
        position = value.coerceIn(0L, duration)
        player?.seekTo(position)
    }
    override fun skip(delta: Long) { updatePosition(); seek(position + delta) }
    override fun selectSpeed(value: Float) { speed = value.takeIf { it in NEXO_PLAYBACK_SPEEDS } ?: 1f; player?.setPlaybackSpeed(speed) }
    override fun toggleMute() { muted = !muted; player?.volume = if (muted) 0f else 1f }
    fun pause() { player?.pause(); updatePosition() }
    fun updatePosition() { player?.let { position = it.currentPosition.coerceAtLeast(0L); buffered = it.bufferedPosition.coerceAtLeast(0L) } }
    fun release() {
        player?.let { NexoMediaFocus.release(it); it.release() }
        player = null
        playing = false; playRequested = false; loading = false; ready = false; seekable = false; failure = null
    }
}

private object NexoMediaFocus {
    private var current: ExoPlayer? = null
    fun claim(player: ExoPlayer) { if (current !== player) current?.pause(); current = player }
    fun release(player: ExoPlayer) { if (current === player) current = null }
}

@Composable
internal fun rememberNexoMediaPlayback(uri: String, durationMs: Long?): NexoMediaPlayback {
    val context = LocalContext.current.applicationContext
    val state = remember(uri) { NexoMediaPlayback(context, uri, durationMs) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(state, lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) state.pause() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); state.release() }
    }
    val active = state.playing || state.loading
    LaunchedEffect(state, active) {
        state.updatePosition()
        while (active) { delay(300); state.updatePosition() }
    }
    return state
}
