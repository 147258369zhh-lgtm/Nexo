package io.github.mangi.nexo.agent.workflow

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import androidx.core.content.ContextCompat
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.voice.SpeechAudioLease
import io.github.mangi.nexo.core.NexoUiContract
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Only the service owns the mic. UI and notification controls are scoped to their recording. */
internal object NotebookRecording {
    private val mutable = MutableStateFlow(NotebookRecordingState())
    val state = mutable.asStateFlow()

    fun start(context: Context, noteId: String?, folderId: String?) {
        val previous = mutable.value
        if (previous.active) return
        val id = UUID.randomUUID().toString()
        if (!mutable.compareAndSet(previous, NotebookRecordingState(NotebookRecordingPhase.STARTING,
                sessionId = id, noteId = noteId))) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            update(id) { it.copy(phase = NotebookRecordingPhase.ERROR, message = "无法使用麦克风，请检查录音权限后重试") }
            return
        }
        try {
            ContextCompat.startForegroundService(context, NotebookRecordingService.startIntent(context, id, folderId))
        } catch (_: RuntimeException) {
            update(id) { it.copy(phase = NotebookRecordingPhase.ERROR, message = "无法开始录音，请保持应用在前台并检查麦克风权限") }
        }
    }

    fun request(id: String?, command: NotebookCaptureCommand) {
        if (id != null) NotebookRecordingService.owner?.request(id, command)
    }

    fun acknowledge(id: String?) {
        mutable.update { if (it.sessionId == id && !it.active) NotebookRecordingState() else it }
    }

    internal fun update(id: String, transform: (NotebookRecordingState) -> NotebookRecordingState) {
        mutable.update { if (it.sessionId == id) transform(it) else it }
    }
}

internal open class NotebookRecordingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var sessionId: String? = null
    private var control: NotebookCaptureControl? = null
    private var job: Job? = null
    private var foregroundActive = false
    private var destroyed = false
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(EXTRA_SESSION)
        if (intent?.action == FINISH) {
            if (id != null) request(id, NotebookCaptureCommand.FINISH)
            if (job?.isActive != true) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        // Any START launch arrives via startForegroundService(); satisfy Android's
        // foreground promotion contract before any early exit or stopSelfResult().
        if (!foregroundActive) {
            try {
                promoteRecording(id.orEmpty())
                foregroundActive = true
            } catch (_: RuntimeException) {
                if (id != null) {
                    NotebookRecording.update(id) {
                        it.copy(phase = NotebookRecordingPhase.ERROR, message = "无法使用麦克风，请检查录音权限后重试")
                    }
                }
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
        }
        if (job?.isActive == true) return START_NOT_STICKY
        val request = NotebookRecording.state.value
        val hasAudioPermission = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (intent?.action != START || id == null || request.sessionId != id ||
            request.phase != NotebookRecordingPhase.STARTING || !hasAudioPermission
        ) {
            if (id != null && request.sessionId == id && request.phase == NotebookRecordingPhase.STARTING && !hasAudioPermission) {
                NotebookRecording.update(id) {
                    it.copy(phase = NotebookRecordingPhase.ERROR, message = "无法使用麦克风，请检查录音权限后重试")
                }
            }
            foregroundActive = false
            demoteRecording()
            stopRecordingSelfResult(startId)
            return START_NOT_STICKY
        }
        owner = this
        sessionId = id
        val commands = NotebookCaptureControl()
        control = commands
        val target = request.noteId
        val folder = intent.getStringExtra(EXTRA_FOLDER)
        job = scope.launch {
            try {
                NotebookRecordingCapture(
                    context = this@NotebookRecordingService,
                    control = commands,
                    openStore = { NotebookRepository(applicationContext) },
                    withAudioLease = { capture -> withRecordingLease(commands, capture) },
                    update = { transform -> NotebookRecording.update(id, transform) },
                ).record(target, folder)
            } finally {
                control = null
                if (owner === this@NotebookRecordingService) owner = null
                if (!destroyed) {
                    foregroundActive = false
                    runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    stopSelf()
                } else scope.cancel()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun withRecordingLease(control: NotebookCaptureControl, capture: suspend () -> Unit) {
        val lease = SpeechAudioLease(
            context = this@NotebookRecordingService,
            interruptOnScreenOff = false,
            interruptOnBecomingNoisy = false,
        ) {
            control.request(NotebookCaptureCommand.INTERRUPTED)
        }
        lease.use {
            it.acquire(playback = false, requestFocus = true)
            capture()
        }
    }

    fun request(id: String, next: NotebookCaptureCommand) {
        if (sessionId != id || NotebookRecording.state.value.phase == NotebookRecordingPhase.SAVING) return
        val commands = control ?: return
        commands.request(next)
        if (next == NotebookCaptureCommand.PAUSE || next == NotebookCaptureCommand.RECORD) {
            runCatching { getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification(id, commands.current == NotebookCaptureCommand.PAUSE)) }
        }
    }

    private fun notification(id: String, paused: Boolean): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "笔记录音", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, NOTIFICATION_ID, NexoUiContract.launchIntent(this, NexoUiContract.ACTION_OPEN_NOTEBOOK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, NOTIFICATION_ID,
            Intent(this, NotebookRecordingService::class.java).setAction(FINISH)
                .setData(Uri.parse("nexo-recording:$id")).putExtra(EXTRA_SESSION, id),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (paused) "笔记录音已暂停" else "正在录制语音笔记")
            .setContentText("点此返回记事本，完成后自动保存").setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "完成并保存", stop).build()).build()
    }

    internal open fun promoteRecording(sessionId: String) {
        startForeground(NOTIFICATION_ID, notification(sessionId, false), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    }

    internal open fun demoteRecording() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    internal open fun stopRecordingSelf(startId: Int) {
        stopSelf(startId)
    }

    internal open fun stopRecordingSelfResult(startId: Int): Boolean = stopSelfResult(startId)

    override fun onTimeout(startId: Int, fgsType: Int) {
        control?.request(NotebookCaptureCommand.INTERRUPTED)
        foregroundActive = false
        demoteRecording()
        stopRecordingSelf(startId)
        super.onTimeout(startId, fgsType)
    }

    override fun onDestroy() {
        destroyed = true
        foregroundActive = false
        control?.request(NotebookCaptureCommand.INTERRUPTED)
        // Let the audio worker close the journaled file and commit any captured samples.
        if (job?.isActive != true) scope.cancel()
        super.onDestroy()
    }

    companion object {
        internal var owner: NotebookRecordingService? = null
            private set
        private const val NOTIFICATION_ID = 1410
        private const val CHANNEL = "nexo_notebook_recording"
        private const val FINISH = "io.github.mangi.nexo.notebook.FINISH_RECORDING"
        private const val START = "io.github.mangi.nexo.notebook.START_RECORDING"
        private const val EXTRA_SESSION = "session"
        private const val EXTRA_FOLDER = "folder"

        fun startIntent(context: Context, id: String, folderId: String?) =
            Intent(context, NotebookRecordingService::class.java).setAction(START)
                .putExtra(EXTRA_SESSION, id).putExtra(EXTRA_FOLDER, folderId)
    }
}
