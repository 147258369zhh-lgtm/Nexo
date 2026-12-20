package io.github.mangi.nexo.fork.a2a

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Foreground owner for the private inbound A2A listener in the isolated :a2a process. */
abstract class A2AInboundListenerService : Service() {
    protected abstract fun createTaskHandler(): A2AInboundTaskHandler
    protected abstract fun notification(channel: String, text: String): Notification

    @Volatile private var transport: A2ATransport? = null
    @Volatile private var lastStartId: Int = -1
    @Volatile private var destroyed: Boolean = false
    @Volatile private var foregroundActive: Boolean = false
    @Volatile private var foregroundStartRejected: Boolean = false
    private val configStore by lazy { A2AInboundConfigStore(applicationContext) }
    private val accessStore by lazy { A2AAccessPolicyStore(applicationContext) }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private val recovery = A2AInboundRecovery(serviceScope, lifecycleMutex)
    protected val requests = A2ARequestWakeLocks(this) { destroyed }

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
        if (action == A2AInboundCommands.ACTION_STOP) {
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
        if (action == A2AInboundCommands.ACTION_RESTART) {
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
        requests.releaseAll()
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
        requests.releaseAll()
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
                tasks = createTaskHandler(),
                snapshot = snapshot,
                tokenProvider = { requests.withRequestWakeLock { configStore.loadToken().orEmpty() } },
                externalEndpointProvider = { configStore.snapshot().advertisedEndpointUrl },
                accessStore = accessStore,
                additionalTokensProvider = { requests.withRequestWakeLock { configStore.loadPeerTokenSecrets() } },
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
        requests.releaseAll()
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

    private fun startForegroundCompat(text: String): Boolean = try {
        promoteForeground(notification(CHANNEL, text))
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

    protected open fun promoteForeground(notification: Notification) {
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

    protected open fun demoteForeground() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    protected open fun stopServiceForTimeout(startId: Int) {
        stopSelf(startId)
    }

    private fun updateNotification(text: String) {
        if (destroyed || !foregroundActive) return
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(CHANNEL, text))
        }
    }

    private companion object {
        private const val CHANNEL = "nexo_a2a_inbound"
        private const val NOTIFICATION_ID = 1113
        private const val MAX_PROBE_FAILURES = 2
    }
}
