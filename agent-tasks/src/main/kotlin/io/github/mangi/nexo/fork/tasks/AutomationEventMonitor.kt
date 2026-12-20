package io.github.mangi.nexo.fork.tasks

import android.app.*
import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.*
import android.content.pm.ServiceInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.IBinder
import android.provider.Settings
import androidx.core.content.ContextCompat
import io.github.mangi.nexo.core.safeLogType
import kotlinx.coroutines.*
import java.util.UUID

/** User-enabled foreground monitor, paired with WorkManager recovery when the ROM stops it. */
abstract class AutomationEventMonitor(
    private val commands: AutomationMonitorCommands,
    private val triggers: AutomationTriggerEngine,
    private val scheduler: TaskWorkScheduler,
    private val geofences: AutomationGeofences,
    private val maxConcurrentRuns: (Context) -> Int,
    private val warnPoll: (message: () -> String) -> Unit,
) : Service() {
    protected abstract fun monitorNotification(): Notification

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val networkTracker = AutomationNetworkTracker()
    private var receiverRegistered = false
    private var networkCallbackRegistered = false
    private var foregroundStartRejected = false
    private fun transports(capabilities: NetworkCapabilities): Set<AutomationNetworkTransport> = buildSet {
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add(AutomationNetworkTransport.WIFI)
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add(AutomationNetworkTransport.MOBILE)
    }
    private fun signalNetwork(network: Network, capabilities: NetworkCapabilities?) {
        val changes = networkTracker.update(network.toString(), capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            capabilities?.let(::transports).orEmpty())
        changes.forEach { scheduler.signal(this, it, "network:$network:${UUID.randomUUID()}", org.json.JSONObject()) }
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val type = when (intent.action) {
                Intent.ACTION_POWER_CONNECTED -> AutomationTrigger.CHARGING
                Intent.ACTION_POWER_DISCONNECTED -> AutomationTrigger.CHARGING_STOPPED
                Intent.ACTION_USER_PRESENT -> AutomationTrigger.UNLOCKED
                Intent.ACTION_SCREEN_ON -> AutomationTrigger.SCREEN_ON
                Intent.ACTION_SCREEN_OFF -> AutomationTrigger.SCREEN_OFF
                BluetoothDevice.ACTION_ACL_CONNECTED -> AutomationTrigger.BLUETOOTH_CONNECTED
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> AutomationTrigger.BLUETOOTH_DISCONNECTED
                "android.intent.action.HEADSET_PLUG" -> if (intent.getIntExtra("state", 0) == 1) {
                    AutomationTrigger.HEADSET_CONNECTED
                } else {
                    AutomationTrigger.HEADSET_DISCONNECTED
                }
                Intent.ACTION_AIRPLANE_MODE_CHANGED -> if (Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1) {
                    AutomationTrigger.AIRPLANE_MODE_ON
                } else {
                    AutomationTrigger.AIRPLANE_MODE_OFF
                }
                else -> AutomationTrigger.STATE
            }
            val payload = if (type == AutomationTrigger.BLUETOOTH_CONNECTED || type == AutomationTrigger.BLUETOOTH_DISCONNECTED) {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return
                val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
                // Permission can be revoked between the check and the Bluetooth IPC.
                try {
                    org.json.JSONObject().put("address", device.address).put("name", device.name ?: "")
                } catch (_: SecurityException) {
                    return
                }
            } else org.json.JSONObject()
            scheduler.signal(context, type, UUID.randomUUID().toString(), payload)
        }
    }
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            // Capabilities arrive immediately after availability; wait so Wi-Fi/cellular can be classified.
        }
        override fun onLost(network: Network) {
            signalNetwork(network, null)
        }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            signalNetwork(network, capabilities)
        }
    }
    override fun onCreate() {
        super.onCreate()
        val notification = monitorNotification()
        val hasForegroundLocation = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val canMonitorLocation = hasForegroundLocation &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        val serviceTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
            if (canMonitorLocation) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        val promoted = try {
            promoteForeground(notification, serviceTypes)
            true
        } catch (securityFailure: SecurityException) {
            // Android can block a location foreground service during boot/background restore.
            if (serviceTypes != ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) {
                try {
                    promoteForeground(notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                    true
                } catch (fallbackFailure: RuntimeException) {
                    handleForegroundStartRejected(fallbackFailure)
                    false
                }
            } else {
                handleForegroundStartRejected(securityFailure)
                false
            }
        } catch (failure: RuntimeException) {
            handleForegroundStartRejected(failure)
            false
        }
        if (!promoted) return
        commands.running.value = true
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_USER_PRESENT); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF)
            addAction("android.intent.action.HEADSET_PLUG"); addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
            if (ContextCompat.checkSelfPermission(this@AutomationEventMonitor, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            }
        }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
        val connectivity = getSystemService(ConnectivityManager::class.java)
        connectivity?.activeNetwork?.let { active ->
            connectivity.getNetworkCapabilities(active)?.let { capabilities ->
                networkTracker.update(active.toString(), capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), transports(capabilities))
            }
        }
        if (connectivity != null) {
            runCatching {
                connectivity.registerDefaultNetworkCallback(callback)
                networkCallbackRegistered = true
            }
        }
        scope.launch {
            var nextFullScanAt = 0L
            while (isActive) {
                try {
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now >= nextFullScanAt) {
                        triggers.poll(this@AutomationEventMonitor)
                        runCatching { geofences.syncGeofences(this@AutomationEventMonitor) }
                        nextFullScanAt = now + 60_000L
                        val dao = triggers.storage(this@AutomationEventMonitor).tasks
                        if (dao.executingCount() < maxConcurrentRuns(this@AutomationEventMonitor) &&
                            dao.nextClaimableRunId(System.currentTimeMillis()) != null
                        ) {
                            scheduler.checkNow(this@AutomationEventMonitor)
                        }
                    } else {
                        triggers.pollAppOpenTriggers(this@AutomationEventMonitor)
                    }
                }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    warnPoll {
                        "AutomationMonitorService poll failed: type=${failure.safeLogType()}"
                    }
                }
                delay(10_000)
            }
        }
    }
    protected open fun promoteForeground(notification: Notification, serviceTypes: Int) {
        startForeground(1762, notification, serviceTypes)
    }

    private fun handleForegroundStartRejected(failure: RuntimeException) {
        foregroundStartRejected = true
        commands.running.value = false
        commands.logger.warn(
            "AutomationMonitorService foreground start rejected: type=${failure.javaClass.simpleName}",
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            if (intent.getBooleanExtra("queued_stop", false) && commands.enabled(this)) return START_NOT_STICKY
            if (stopSelfResult(startId)) {
                getSharedPreferences("automation-monitor", 0).edit().putBoolean("enabled", false).apply()
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            }
            return START_NOT_STICKY
        }
        if (foregroundStartRejected || !commands.enabled(this)) {
            if (stopSelfResult(startId)) {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            }
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        if (stopSelfResult(startId)) {
            commands.running.value = false
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        }
        super.onTimeout(startId, fgsType)
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        commands.running.value = false
        scope.cancel()
        runCatching { geofences.removeAll(this) }
        if (receiverRegistered) {
            receiverRegistered = false
            runCatching { unregisterReceiver(receiver) }
        }
        if (networkCallbackRegistered) {
            networkCallbackRegistered = false
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback) }
        }
        super.onDestroy()
    }
}
