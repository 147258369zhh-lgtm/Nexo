package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.run.ExecutionStopQueue
import io.github.zhh_lgtm.nexo.run.ExecutionLeaseRegistry
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.overlay.AgentOverlayStatus
import io.github.mangi.nexo.agent.overlay.localizedText
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.core.NexoUiContract
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** 只在用户任务存活期间持有前台执行生命周期；进程被系统停止后不重放任务。 */
internal open class AgentExecutionService : Service() {
    private val stopQueue = ExecutionStopQueue { failure ->
        AndroidAgentLogger.warn("Execution task stop failed: type=${failure.safeLogType()}")
    }
    private val owner = ownerSequence.incrementAndGet()
    private var foregroundActive = false
    private var latestStartId = 0
    @Volatile private var startRejected = false
    private val petPrefListener: () -> Unit = {
        mainHandler.post { if (instance === this && foregroundActive) refreshNotification() }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        PetNotificationPreferences.addListener(petPrefListener)
        leases.attachOwner(owner)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.execution_channel), NotificationManager.IMPORTANCE_LOW),
        )
        ensureForeground()
    }

    private fun ensureForeground() {
        if (foregroundActive || startRejected) return
        leases.attachOwner(owner)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification())
            }
            foregroundActive = true
            startRejected = false
        } catch (failure: RuntimeException) {
            startRejected = true
            AndroidAgentLogger.warn("Execution service foreground failed: type=${failure.safeLogType()}")
            stopTasks(startFailed = true)
            mainHandler.post { if (instance === this && !foregroundActive) refreshNotification() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        leases.attachOwner(owner)
        when (intent?.action) {
            ACTION_STOP -> stopTasks()
            ACTION_GUI_PAUSE, ACTION_GUI_RESUME -> {
                intent.data?.lastPathSegment?.let { runId ->
                    AgentRuntimeService.onQuietGuiAction(RunProgressPresentation.GuiAction(runId, intent.action == ACTION_GUI_RESUME))
                }
                refreshNotification()
            }
            else -> {
                startRejected = false
                ensureForeground()
                intent?.getStringExtra(EXTRA_HANDOFF_ID)?.let { id ->
                    pendingHandoffs.remove(id)?.complete(foregroundActive)
                }
                refreshNotification()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        foregroundActive = false
        startRejected = false
        PetNotificationPreferences.removeListener(petPrefListener)
        if (instance === this) instance = null
        // 销毁时同样收回本服务拥有的任务。回收在独立有界工作线程上完成，不阻塞 Main。
        stopQueue.close(leases.drainOwner(owner))
        super.onDestroy()
    }

    private fun stopTasks(startFailed: Boolean = false) {
        if (startFailed) pendingHandoffs.values.forEach { it.complete(false) }
        val callbacks = leases.drain(startFailed)
        stopQueue.submit(callbacks) {
            mainHandler.post { if (instance === this) refreshNotification() }
        }
    }

    private fun refreshNotification() {
        if (leases.closeOwnerIfIdle(owner)) {
            if (latestStartId != 0 && stopSelfResult(latestStartId)) {
                foregroundActive = false
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
        } else {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
        }
    }

    private fun notification(): Notification {
        val status = runStatus
        val open = PendingIntent.getActivity(
            this, 0, NexoUiContract.launchIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, io.github.mangi.nexo.agent.runtime.AgentExecutionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val taskCount = if (activeRunCount > 0) activeRunCount else leases.count()
        val detailText = executionText(this, status, taskCount)
        val showPet = PetNotificationPreferences.isEnabled()
        val petMood = NexoNotificationPetBadge.moodForOverlayStatus(status)
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.execution_title))
            .setContentText(detailText)
            .setColor(BRAND_ACCENT_COLOR)
            .setUsesChronometer(true)
            .setShowWhen(true)
            .setWhen(runStartedAtMs)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.execution_stop), stop).build())
        if (showPet) {
            builder.setLargeIcon(Icon.createWithBitmap(NexoNotificationPetBadge.renderLargeBadge(this, petMood)))
        }
        val currentStep = progressCurrent
        val totalSteps = progressTotal
        if (totalSteps > 0 && (status == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA)) {
            builder.setProgress(totalSteps, currentStep.coerceIn(0, totalSteps), false)
        }
        quietGuiControl?.let { control ->
            val intent = Intent(this, io.github.mangi.nexo.agent.runtime.AgentExecutionService::class.java)
                .setAction(if (control.resume) ACTION_GUI_RESUME else ACTION_GUI_PAUSE)
                .setData(android.net.Uri.Builder().scheme("nexo-control").appendPath(control.runId).build())
            val pending = PendingIntent.getService(this, 2, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(Notification.Action.Builder(null,
                getString(if (control.resume) R.string.overlay_resume else R.string.overlay_pause), pending).build())
        }
        // 只有允许显示进度的 Agent run 才申请提升为 Live Update；终端会话、Linux 启动等长驻任务不属于"正在进行、需要持续关注"的活动。
        if (status != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            val progressStyle = Notification.ProgressStyle().apply {
                if (totalSteps > 0) {
                    setProgressSegments(listOf(Notification.ProgressStyle.Segment(totalSteps)))
                    setProgress(currentStep.coerceIn(0, totalSteps))
                } else {
                    setProgressIndeterminate(true)
                }
                if (showPet) {
                    setProgressTrackerIcon(
                        Icon.createWithBitmap(NexoNotificationPetBadge.renderTrackerBadge(this@AgentExecutionService, petMood)),
                    )
                }
            }
            builder
                .setStyle(progressStyle)
                .setShortCriticalText(status.shortText())
            // 请求方法从 API 36.1 才公开；标准 extra 也可供支持该协议的 API 36 系统读取。
            builder.extras.putBoolean("android.requestPromotedOngoing", true)
        } else {
            builder.setStyle(Notification.BigTextStyle().bigText(detailText))
        }
        return builder.build()
    }

    /** 状态栏胶囊约 7 个字符可完整显示；更长时只取动作，工具名留在展开态。 */
    private fun AgentOverlayStatus.shortText(): String = when (this) {
        is AgentOverlayStatus.RunningTool, is AgentOverlayStatus.HostedToolRunning -> getString(R.string.execution_chip_running)
        AgentOverlayStatus.Paused -> getString(R.string.overlay_paused)
        AgentOverlayStatus.Stopping -> getString(R.string.overlay_stopping)
        AgentOverlayStatus.GeneratingAnswer -> getString(R.string.execution_chip_answering)
        else -> getString(R.string.overlay_reasoning)
    }

    companion object {
        private const val CHANNEL = "nexo_execution"
        private const val NOTIFICATION_ID = 1107
        private const val ACTION_GUI_PAUSE = "nexo.execution.QUIET_GUI_PAUSE"
        private const val ACTION_GUI_RESUME = "nexo.execution.QUIET_GUI_RESUME"
        private const val ACTION_STOP = "io.github.mangi.nexo.action.STOP_USER_EXECUTION"
        private const val EXTRA_HANDOFF_ID = "execution_handoff_id"
        private val pendingHandoffs = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
        private const val BRAND_ACCENT_COLOR = 0xFF3482FF.toInt()
        private val leases = ExecutionLeaseRegistry()
        private val ownerSequence = AtomicLong()
        private val mainHandler = Handler(Looper.getMainLooper())
        @Volatile private var instance: AgentExecutionService? = null
        private var runStatus: AgentOverlayStatus? = null
        private var activeRunCount = 0
        private var quietGuiControl: RunProgressPresentation.GuiAction? = null
        private var publishedPresentation: RunProgressPresentation.NotificationKey? = null
        private var progressCurrent = 0
        private var progressTotal = 0
        private var runStartedAtMs = System.currentTimeMillis()

        internal fun hasVisibleControlNotification(): Boolean {
            val service = instance?.takeIf { it.foregroundActive } ?: return false
            val manager = service.getSystemService(NotificationManager::class.java)
            return manager.areNotificationsEnabled() &&
                manager.getNotificationChannel(CHANNEL)?.importance?.let { it != NotificationManager.IMPORTANCE_NONE } == true
        }

        /** null 表示没有可展示的进度，任务和前台租约仍可能在运行。只在通知呈现变化时刷新。 */
        fun updateRunStatus(
            context: Context,
            status: AgentOverlayStatus?,
            activeRunCount: Int,
            quietGuiControl: RunProgressPresentation.GuiAction? = null,
            progressCurrent: Int = 0,
            progressTotal: Int = 0,
        ) {
            mainHandler.post {
                val hadStatus = runStatus != null
                runStatus = status
                if (!hadStatus && status != null) {
                    runStartedAtMs = System.currentTimeMillis()
                }
                this.activeRunCount = activeRunCount
                val count = if (activeRunCount > 0) activeRunCount else leases.count()
                this.quietGuiControl = quietGuiControl
                val progressChanged = this.progressCurrent != progressCurrent || this.progressTotal != progressTotal
                this.progressCurrent = progressCurrent.coerceAtLeast(0)
                this.progressTotal = progressTotal.coerceAtLeast(0)
                val presentation = RunProgressPresentation.NotificationKey(executionText(context, status, count),
                    status?.let { current -> instance?.run { current.shortText() } }.orEmpty(), status != null, quietGuiControl)
                if (presentation == publishedPresentation && !progressChanged) return@post
                publishedPresentation = presentation
                instance?.takeIf { it.foregroundActive }?.refreshNotification()
            }
        }

        private fun executionText(context: Context, status: AgentOverlayStatus?, taskCount: Int): String {
            val summary = context.resources.getQuantityString(R.plurals.execution_summary, taskCount, taskCount)
            return when {
                status == null -> summary
                taskCount <= 1 -> status.localizedText(context.resources)
                else -> "$summary · ${status.localizedText(context.resources)}"
            }
        }

        /** 必须从有效的用户入口取得引用，再创建会话或子进程；失败时调用方不启动任务。 */
        fun acquire(
            context: Context,
            id: String,
            allowBoundFallback: Boolean = false,
            onStop: () -> Unit,
        ): Boolean {
            // Reset any prior transient background FGS rejection before re-attempting so a single
            // Android 12+ background denial never permanently latches the singleton.
            instance?.let { current ->
                if (current.startRejected) current.startRejected = false
            }
            if (!leases.acquire(id, allowBoundFallback, onStop)) return true
            return try {
                context.applicationContext.startForegroundService(Intent(context, io.github.mangi.nexo.agent.runtime.AgentExecutionService::class.java))
                true
            } catch (failure: RuntimeException) {
                leases.release(id)
                AndroidAgentLogger.warn("Execution service start rejected: type=${failure.safeLogType()}")
                false
            }
        }

        fun release(id: String) {
            leases.release(id)
            mainHandler.post { instance?.refreshNotification() }
        }

        internal suspend fun acquireForHandoff(context: Context, id: String, onStop: () -> Unit): Boolean {
            val acknowledgement = CompletableDeferred<Boolean>()
            pendingHandoffs[id] = acknowledgement
            // A failed promotion rejects the pending acknowledgement above. Only a
            // real stop should consume the durable claims on the stop queue.
            if (!leases.acquire(id, allowBoundFallback = true, onStop = {
                    try {
                        onStop()
                    } finally {
                        acknowledgement.complete(false)
                    }
                })) {
                pendingHandoffs.remove(id, acknowledgement)
                return false
            }
            try {
                val intent = Intent(context.applicationContext, AgentExecutionService::class.java)
                    .putExtra(EXTRA_HANDOFF_ID, id)
                context.applicationContext.startForegroundService(intent)
                return withTimeoutOrNull(10_000L) { acknowledgement.await() } == true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: RuntimeException) {
                AndroidAgentLogger.warn("Execution service handoff rejected: type=${failure.safeLogType()}")
                return false
            } finally {
                pendingHandoffs.remove(id, acknowledgement)
            }
        }
    }
}
