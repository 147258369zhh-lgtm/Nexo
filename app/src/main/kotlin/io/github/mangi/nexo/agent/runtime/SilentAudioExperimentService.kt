package io.github.mangi.nexo.agent.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import io.github.mangi.nexo.R
import io.github.mangi.nexo.core.NexoUiContract
import io.github.mangi.nexo.data.repository.ToolBoundaryPreferencesStore
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** User-started background audio keep-alive experiment. It provides no service-survival guarantee. */
internal class SilentAudioExperimentService : Service() {
    private var worker: Thread? = null
    private var mediaSession: MediaSession? = null
    private val stopped = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var retryAttempts = 0
    private val retryAudio = Runnable {
        worker = null
        if (!stopped.get() && ToolBoundaryPreferencesStore.silentAudioExperimentEnabled(this)) startExperiment()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || !ToolBoundaryPreferencesStore.silentAudioExperimentEnabled(this)) {
            if (intent?.getBooleanExtra("queued_stop", false) == true && ToolBoundaryPreferencesStore.silentAudioExperimentEnabled(this)) return START_NOT_STICKY
            if (stopSelfResult(startId)) {
                ToolBoundaryPreferencesStore.setSilentAudioExperimentEnabled(this, false)
                stopExperiment()
            }
            return START_NOT_STICKY
        }
        try {
            createNotificationChannel()
            val notification = notification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            retryAttempts = 0
            mainHandler.removeCallbacks(retryAudio)
            startExperiment()
        } catch (failure: RuntimeException) {
            android.util.Log.w("NexoKeepAlive", "audio start failed: ${failure.javaClass.simpleName}")
            if (stopSelfResult(startId)) {
                ToolBoundaryPreferencesStore.setSilentAudioExperimentEnabled(this, false)
                stopExperiment()
            }
        }
        return START_NOT_STICKY
    }

    private fun startExperiment() {
        if (worker?.isAlive == true) return
        stopped.set(false)
        mediaSession?.release()
        val session = MediaSession(this, "NexoSilentAudioExperiment")
        mediaSession = session
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, "Nexo 后台保护实验")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "静音音频保活")
                .build(),
        )
        session.setPlaybackState(
            PlaybackState.Builder().setActions(0L)
                .setState(PlaybackState.STATE_PLAYING, 0L, 1f).build(),
        )
        session.isActive = true
        val audioManager = getSystemService(AudioManager::class.java)
        worker = thread(name = "nexo-silent-audio-experiment", isDaemon = true) {
            var localTrack: AudioTrack? = null
            runCatching {
                val minimum = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                check(minimum > 0) { "AUDIO_FORMAT_UNSUPPORTED" }
                val audioTrack = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build(),
                    )
                    .setBufferSizeInBytes(maxOf(minimum, PCM_FRAME.size))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                localTrack = audioTrack
                audioTrack.play()
                while (!stopped.get() && !Thread.currentThread().isInterrupted) {
                    val inCall = audioManager.mode in setOf(
                        AudioManager.MODE_IN_CALL,
                        AudioManager.MODE_IN_COMMUNICATION,
                        AudioManager.MODE_RINGTONE,
                    )
                    if (inCall) {
                        audioTrack.pause()
                        audioTrack.flush()
                        Thread.sleep(1_000)
                    } else {
                        if (audioTrack.playState != AudioTrack.PLAYSTATE_PLAYING) audioTrack.play()
                        audioTrack.write(PCM_FRAME, 0, PCM_FRAME.size, AudioTrack.WRITE_BLOCKING)
                    }
                }
            }.onFailure { failure ->
                if (!stopped.get()) android.util.Log.w("NexoKeepAlive", "audio experiment failed: ${failure.javaClass.simpleName}")
            }
            localTrack?.let { current ->
                runCatching { if (current.playState == AudioTrack.PLAYSTATE_PLAYING) current.stop() }
                runCatching { current.release() }
            }
            val finishedWorker = Thread.currentThread()
            mainHandler.post {
                if (worker !== finishedWorker) return@post
                worker = null
                if (stopped.get()) return@post
                mediaSession?.let { session ->
                    runCatching { session.setPlaybackState(PlaybackState.Builder().setState(PlaybackState.STATE_PAUSED, 0L, 0f).build()) }
                }
                val delays = longArrayOf(2_000L, 4_000L, 8_000L, 16_000L, 32_000L)
                val delay = delays.getOrNull(retryAttempts++) ?: 60_000L
                mainHandler.removeCallbacks(retryAudio)
                mainHandler.postDelayed(retryAudio, delay)
            }
        }
    }

    private fun notification(): Notification {
        val launch = PendingIntent.getActivity(
            this,
            0,
            NexoUiContract.launchIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, SilentAudioExperimentService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Nexo 后台保护实验")
            .setContentText("静音音频实验正在运行")
            .setContentIntent(launch)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "停止实验", stop).build())
        mediaSession?.sessionToken?.let { token ->
            builder.setStyle(Notification.MediaStyle().setMediaSession(token))
        }
        return builder.build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "后台保护实验", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private fun stopExperiment() {
        stopped.set(true)
        mainHandler.removeCallbacks(retryAudio)
        worker?.interrupt()
        worker = null
        mediaSession?.let { session ->
            runCatching { session.isActive = false }
            runCatching { session.release() }
        }
        mediaSession = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        stopExperiment()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_START = "io.github.mangi.nexo.action.START_SILENT_AUDIO_EXPERIMENT"
        private const val ACTION_STOP = "io.github.mangi.nexo.action.STOP_SILENT_AUDIO_EXPERIMENT"
        private const val CHANNEL_ID = "nexo_silent_audio_experiment"
        private const val NOTIFICATION_ID = 4617
        private const val SAMPLE_RATE = 8_000
        private val PCM_FRAME = ByteArray(1_600).also { pcm ->
            repeat(800) { index ->
                val sample = when (index % 4) { 0 -> 2; 2 -> -2; else -> 0 }
                pcm[index * 2] = (sample and 0xff).toByte()
                pcm[index * 2 + 1] = ((sample shr 8) and 0xff).toByte()
            }
        }

        @Synchronized fun setEnabled(context: Context, enabled: Boolean): Boolean {
            val app = context.applicationContext
            if (!ToolBoundaryPreferencesStore.setSilentAudioExperimentEnabled(app, enabled)) return false
            if (enabled) {
                val intent = Intent(app, SilentAudioExperimentService::class.java).setAction(ACTION_START)
                runCatching { ContextCompat.startForegroundService(app, intent) }.onFailure {
                    ToolBoundaryPreferencesStore.setSilentAudioExperimentEnabled(app, false)
                }
            } else {
                runCatching { app.startService(Intent(app, SilentAudioExperimentService::class.java).setAction(ACTION_STOP).putExtra("queued_stop", true)) }
                    .onFailure { app.stopService(Intent(app, SilentAudioExperimentService::class.java)) }
            }
            return true
        }
    }
}
