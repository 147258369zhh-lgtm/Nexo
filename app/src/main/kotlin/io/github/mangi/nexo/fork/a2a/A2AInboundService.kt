package io.github.mangi.nexo.fork.a2a

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import io.github.mangi.nexo.R
import io.github.mangi.nexo.core.NexoUiContract
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Foreground owner for the private inbound A2A listener in the isolated :a2a process. */
internal open class A2AInboundService : Service() {
    @Volatile private var transport: A2ATransport? = null
    @Volatile private var lastStartId: Int = -1
    @Volatile private var destroyed: Boolean = false
    @Volatile private var foregroundActive: Boolean = false
    @Volatile private var foregroundStartRejected: Boolean = false
    private val configStore by lazy { A2AInboundConfigStore(applicationContext) }
    private val accessStore by lazy { A2AAccessPolicyStore(applicationContext) }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private val wakeLockMutex = Any()
    private val recovery = A2AInboundRecovery(serviceScope, lifecycleMutex)
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeWakeRequests = 0

    override fun onCreate() {
        super.onCreate()
        destroyed = false
        foregroundActive = false
        foregroundStartRejected = false
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL, "A2A incoming endpoint", NotificationManager.IMPORTANCE_LOW),
        )
        startForegroundCompat("Starting private A2A endpoint")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val action = intent?.action
        if (action == ACTION_STOP) {
            serviceScope.launch {
                lifecycleMutex.withLock {
                    runCatching { configStore.setEnabled(false) }
                    stopListenerLocked(startId)
                }
            }
            return START_NOT_STICKY
        }
        if (foregroundStartRejected || destroyed) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val enabled = runCatching { configStore.isEnabled() }.getOrDefault(false)
        if (!enabled) {
            serviceScope.launch {
                lifecycleMutex.withLock {
                    if (destroyed) return@withLock
                    runCatching { configStore.setLastError(null) }
                    stopListenerLocked(startId)
                }
            }
            return START_NOT_STICKY
        }
        if (action == ACTION_RESTART) {
            serviceScope.launch {
                lifecycleMutex.withLock {
                    if (destroyed) return@withLock
                    recovery.cancelLocked()
                    stopEngineLocked()
                    startListenerIfNeededLocked(startId)
                }
            }
            return START_STICKY
        }
        serviceScope.launch {
            lifecycleMutex.withLock {
                if (destroyed) return@withLock
                val snapshot = configStore.snapshot()
                if (!snapshot.enabled) {
                    configStore.setLastError(null)
                    stopListenerLocked(startId)
                    return@withLock
                }
                startListenerIfNeededLocked(startId, snapshot)
            }
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        destroyed = true
        foregroundActive = false
        demoteForeground()
        stopServiceForTimeout(startId)
        super.onTimeout(startId, fgsType)
        val activeTransport = transport
        transport = null
        recovery.close()
        releaseAllRequestWakeLocks()
        Thread({
            runCatching { activeTransport?.stop() }
            runCatching { configStore.setLastError("A2A foreground service timed out") }
            runCatching { configStore.setProbeState(false, null) }
        }, "nexo-a2a-timeout-cleanup").apply {
            isDaemon = true
            start()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        destroyed = true
        foregroundActive = false
        val activeTransport = transport
        transport = null
        recovery.close()
        if (activeTransport != null) {
            // Keep socket and persistent-task DB teardown off the main thread.
            Thread({
                runCatching { activeTransport.stop() }
                runCatching { configStore.setProbeState(false, null) }
            }, "nexo-a2a-shutdown").apply {
                isDaemon = true
                start()
            }
        }
        serviceScope.cancel()
        releaseAllRequestWakeLocks()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // This foreground endpoint is intentionally independent from the task/Activity lifecycle.
        super.onTaskRemoved(rootIntent)
    }

    private suspend fun startListenerIfNeededLocked(
        startId: Int?,
        initialSnapshot: A2AInboundSnapshot? = null,
    ) {
        if (destroyed || foregroundStartRejected) return
        if (transport != null) {
            startHealthMonitorLocked()
            return
        }
        val snapshot = initialSnapshot ?: configStore.snapshot()
        if (!snapshot.enabled) {
            stopListenerLocked(startId)
            return
        }
        if (snapshot.token.isBlank()) {
            configStore.setLastError("Unable to create the inbound bearer token")
            stopListenerLocked(startId)
            return
        }
        var createdTransport: A2ATransport? = null
        try {
            val created = A2ATransportFactory.create(
                context = applicationContext,
                snapshot = snapshot,
                tokenProvider = { withRequestWakeLock { configStore.loadToken().orEmpty() } },
                externalEndpointProvider = { configStore.snapshot().advertisedEndpointUrl },
                accessStore = accessStore,
                additionalTokensProvider = { withRequestWakeLock { configStore.loadPeerTokenSecrets() } },
            )
            createdTransport = created
            created.startSuspend()
            if (destroyed) {
                runCatching { created.stop() }
                return
            }
            this.transport = created
            configStore.setLastError(null)
            configStore.setProbeState(true, created.currentAddress())
            startHealthMonitorLocked()
            updateNotification(
                "Listening via ${snapshot.transportMode} on " +
                    (created.currentAddress() ?: "port ${snapshot.port}"),
            )
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            runCatching { createdTransport?.stop() }
            transport = null
            throw cancelled
        } catch (failure: Throwable) {
            runCatching { createdTransport?.stop() }
            transport = null
            configStore.setLastError(failure.message ?: failure.javaClass.simpleName)
            configStore.setProbeState(false, null)
            updateNotification("A2A endpoint failed to start")
            if (!destroyed) scheduleRestartLocked("start-failed")
        }
    }

    private fun stopListenerLocked(stopStartId: Int?) {
        recovery.cancelLocked()
        stopEngineLocked()
        releaseAllRequestWakeLocks()
        runCatching { configStore.setProbeState(false, null) }
        foregroundActive = false
        if (stopStartId == null) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
        } else if (stopStartId == lastStartId) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelfResult(stopStartId)
        }
    }

    private fun stopEngineLocked() {
        val active = transport
        transport = null
        runCatching { active?.stop() }
    }

    private fun startHealthMonitorLocked() {
        recovery.monitorLocked(
            enabledPort = { configStore.snapshot().takeIf { it.enabled }?.port },
            onDisabled = { if (!destroyed) stopListenerLocked(lastStartId.takeIf { it > 0 }) },
            onProbe = { port, healthy, consecutiveProbeFailures ->
                if (destroyed) return@monitorLocked
                val address = transport?.currentAddress()
                configStore.setProbeState(healthy, address)
                if (healthy) {
                    updateNotification("Listening on ${address ?: "port $port"}")
                } else {
                    updateNotification("Health probe failed ($consecutiveProbeFailures/$MAX_PROBE_FAILURES)")
                    if (consecutiveProbeFailures >= MAX_PROBE_FAILURES) {
                        scheduleRestartLocked("health-probe-failed")
                    }
                }
            },
        )
    }

    private fun scheduleRestartLocked(reason: String) {
        recovery.scheduleRetryLocked(
            onScheduled = {
                configStore.setLastError("A2A service restart scheduled: $reason")
                stopEngineLocked()
                configStore.recordRestart()
            },
            retry = {
                if (!destroyed) startListenerIfNeededLocked(lastStartId.takeIf { it > 0 })
            },
        )
    }

    /** Acquires a bounded partial wake lock solely while an inbound request is actively executing. */
    internal fun acquireRequestWakeLock(timeoutMs: Long = REQUEST_WAKELOCK_TIMEOUT_MS) {
        if (destroyed) return
        val boundedMs = timeoutMs.coerceIn(MIN_REQUEST_WAKELOCK_MS, MAX_REQUEST_WAKELOCK_MS)
        synchronized(wakeLockMutex) {
            if (destroyed) return
            activeWakeRequests += 1
            val lock = wakeLock ?: getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Nexo:A2AInboundRequest")
                ?.apply { setReferenceCounted(false) }
                ?.also { wakeLock = it }
            runCatching { lock?.acquire(boundedMs) }
        }
    }

    /** Immediately releases the request wake lock once no inbound requests remain active. */
    internal fun releaseRequestWakeLock() {
        synchronized(wakeLockMutex) {
            activeWakeRequests = (activeWakeRequests - 1).coerceAtLeast(0)
            if (activeWakeRequests == 0) {
                runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
            }
        }
    }

    internal fun <T> withRequestWakeLock(
        timeoutMs: Long = REQUEST_WAKELOCK_TIMEOUT_MS,
        block: () -> T,
    ): T {
        acquireRequestWakeLock(timeoutMs)
        return try {
            block()
        } finally {
            releaseRequestWakeLock()
        }
    }

    internal fun isWakeLockHeld(): Boolean = synchronized(wakeLockMutex) {
        wakeLock?.isHeld == true
    }

    private fun releaseAllRequestWakeLocks() {
        synchronized(wakeLockMutex) {
            activeWakeRequests = 0
            runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
            wakeLock = null
        }
    }

    private fun startForegroundCompat(text: String): Boolean = try {
        promoteForeground(notification(text))
        foregroundActive = true
        true
    } catch (failure: RuntimeException) {
        foregroundActive = false
        foregroundStartRejected = true
        runCatching {
            configStore.setLastError("A2A foreground service start denied: ${failure.javaClass.simpleName}")
        }
        runCatching { configStore.setProbeState(false, null) }
        stopSelf()
        false
    }

    internal open fun promoteForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    internal open fun demoteForeground() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    internal open fun stopServiceForTimeout(startId: Int) {
        stopSelf(startId)
    }

    private fun updateNotification(text: String) {
        if (destroyed || !foregroundActive) return
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(text))
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            NexoUiContract.launchIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, io.github.mangi.nexo.fork.a2a.A2AInboundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Nexo A2A endpoint")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "nexo_a2a_inbound"
        private const val NOTIFICATION_ID = 1113
        internal const val ACTION_STOP = "io.github.mangi.nexo.action.STOP_A2A_INBOUND"
        internal const val ACTION_RESTART = "io.github.mangi.nexo.action.RESTART_A2A_INBOUND"
        private const val MAX_PROBE_FAILURES = 2
        private const val MIN_REQUEST_WAKELOCK_MS = 1_000L
        private const val REQUEST_WAKELOCK_TIMEOUT_MS = 60_000L
        private const val MAX_REQUEST_WAKELOCK_MS = 180_000L

        fun start(context: Context): Boolean {
            val app = context.applicationContext ?: context
            return try {
                app.startForegroundService(Intent(app, io.github.mangi.nexo.fork.a2a.A2AInboundService::class.java))
                true
            } catch (failure: RuntimeException) {
                runCatching {
                    A2AInboundConfigStore(app).setLastError(
                        "A2A foreground service start denied: ${failure.javaClass.simpleName}",
                    )
                }
                false
            }
        }

        fun stop(context: Context): Boolean {
            val app = context.applicationContext ?: context
            val stopIntent = Intent(app, io.github.mangi.nexo.fork.a2a.A2AInboundService::class.java)
                .setAction(ACTION_STOP)
            return try {
                app.startService(stopIntent)
                true
            } catch (_: RuntimeException) {
                runCatching {
                    app.stopService(Intent(app, io.github.mangi.nexo.fork.a2a.A2AInboundService::class.java))
                }.getOrDefault(false)
            }
        }

        fun restart(context: Context): Boolean {
            val app = context.applicationContext ?: context
            return try {
                app.startForegroundService(
                    Intent(app, io.github.mangi.nexo.fork.a2a.A2AInboundService::class.java).setAction(ACTION_RESTART),
                )
                true
            } catch (failure: RuntimeException) {
                runCatching {
                    A2AInboundConfigStore(app).setLastError(
                        "A2A foreground service restart denied: ${failure.javaClass.simpleName}",
                    )
                }
                false
            }
        }
    }
}
