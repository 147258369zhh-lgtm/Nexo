package io.github.mangi.nexo.agent.device.wirelessadb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import io.github.mangi.nexo.agent.device.LocalNetworkPermission
import io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedServerClient
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier
import java.nio.charset.StandardCharsets
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

interface WirelessAdbSettings {
    val connectionChanges: kotlinx.coroutines.flow.StateFlow<Long>
    fun pair(context: Context, code: CharArray): WirelessAdbPairClient.PairResult
    fun setEnabled(context: Context, enabled: Boolean)
    fun checkConnection(context: Context): WirelessAdbRuntime.ConnectionResult
    fun forget(context: Context): Boolean
}

object WirelessAdbRuntime : WirelessAdbSettings {
    private val lock = Any()
    private val settingsLock = Any()
    @Volatile private var identityStore: WirelessAdbIdentityStore? = null
    @Volatile private var lastKnownCanAttempt: Boolean = false
    private val mutableConnectionChanges = MutableStateFlow(0L)
    override val connectionChanges = mutableConnectionChanges.asStateFlow()
    @Volatile private var session = newSession()

    fun isLastKnownAvailable(): Boolean = lastKnownCanAttempt

    fun initialize(context: Context) {
        val appContext = context.applicationContext
        val available = synchronized(settingsLock) {
            identityStore = WirelessAdbIdentityStore(appContext)
            (connectionAccess(appContext).failure == null).also { lastKnownCanAttempt = it }
        }
        if (available) {
            NexoPrivilegedServerClient.default().onTierGranted(PrivilegedTier.TIER_2_WIRELESS_ADB)
        }
    }

    fun canAttemptConnection(context: Context): Boolean =
        connectionSnapshot(context).canAttempt

    fun connectionSnapshot(context: Context): ConnectionSnapshot = synchronized(settingsLock) {
        val access = connectionAccess(context)
        ConnectionSnapshot(
            paired = access.identity != null,
            enabled = access.enabled && access.identity != null,
            connected = access.failure == null && session.client?.isOpen == true,
            unavailableReason = access.failure,
        ).also { lastKnownCanAttempt = it.canAttempt }
    }

    fun closeRunConnection() = synchronized(lock) { session.closeConnection() }

    override fun setEnabled(context: Context, enabled: Boolean) {
        synchronized(settingsLock) {
            if (!enabled) {
                revokeSession()
                store(context).setEnabled(false)
            } else {
                store(context).setEnabled(true)
                lastKnownCanAttempt = connectionAccess(context).failure == null
                NexoPrivilegedServerClient.default().onTierGranted(PrivilegedTier.TIER_2_WIRELESS_ADB)
            }
            notifyConnectionChanged()
        }
    }

    override fun pair(context: Context, code: CharArray): WirelessAdbPairClient.PairResult {
        val current = synchronized(settingsLock) { session }
        return synchronized(lock) {
            try {
                if (current.isRevoked) return WirelessAdbPairClient.PairResult.ConnectionFailure
                current.closeConnection()
                if (LocalNetworkPermission.accessState(context) == LocalNetworkPermission.AccessState.DENIED) {
                    return WirelessAdbPairClient.PairResult.LocalNetworkPermissionRequired
                }
                val store = store(context)
                val identity = synchronized(settingsLock) {
                    if (current.isRevoked) return WirelessAdbPairClient.PairResult.ConnectionFailure
                    runCatching { store.identityForPairing() }.getOrElse {
                        return WirelessAdbPairClient.PairResult.UnsupportedIdentity
                    }
                }
                val pairingPort = discoverLocalAdbEndpoint(context, current, ADB_PAIRING_SERVICE)?.port
                    ?: return if (current.isRevoked) WirelessAdbPairClient.PairResult.ConnectionFailure
                    else WirelessAdbPairClient.PairResult.PairingServiceNotFound
                var pairedGuid: String? = null
                val result = WirelessAdbPairClient.pair(pairingPort, code, identity, socketFactory = { openSocket(current) }) {
                    pairedGuid = it
                }
                synchronized(settingsLock) {
                    when {
                        current.isRevoked -> WirelessAdbPairClient.PairResult.ConnectionFailure
                        result != WirelessAdbPairClient.PairResult.Paired -> result
                        pairedGuid?.let(store::markPaired) == true -> result.also {
                            lastKnownCanAttempt = connectionAccess(context).failure == null
                            NexoPrivilegedServerClient.default().onTierGranted(PrivilegedTier.TIER_2_WIRELESS_ADB)
                            notifyConnectionChanged()
                        }
                        else -> WirelessAdbPairClient.PairResult.ProtocolFailure
                    }
                }
            } finally {
                current.closeConnection()
                code.fill('\u0000')
            }
        }
    }

    override fun forget(context: Context): Boolean = synchronized(settingsLock) {
        revokeSession()
        store(context).forget().also { notifyConnectionChanged() }
    }

    override fun checkConnection(context: Context): ConnectionResult =
        withConnection(context, { it }, verifyExisting = true) { _, _ -> ConnectionResult.Connected }

    fun executeInputCommand(context: Context, command: String): WirelessAdbWireClient.ShellResult {
        if (!isAllowedInputCommand(command)) {
            return WirelessAdbWireClient.ShellResult.failed("ADB_COMMAND_NOT_ALLOWED")
        }
        return executeShell(context, command, input = true)
    }

    fun inputText(context: Context, text: String): WirelessAdbWireClient.ShellResult {
        if (text.isEmpty() || text.length > MAX_INPUT_TEXT_CHARS ||
            text.any { it == '\u0000' || it == '\n' || it == '\r' || it.isISOControl() }) {
            return WirelessAdbWireClient.ShellResult.failed("INVALID_INPUT_TEXT")
        }
        val command = "input text '" + text.replace("'", "'\\''") + "'"
        return executeShell(context, command, input = true)
    }

    fun readUiTree(context: Context): WirelessAdbWireClient.ShellResult = executeShell(
        context,
        "uiautomator dump --compressed /data/local/tmp/nexo_window.xml >/dev/null && " +
            "cat /data/local/tmp/nexo_window.xml && rm -f /data/local/tmp/nexo_window.xml",
    )

    fun readWindowState(context: Context): WirelessAdbWireClient.ShellResult = executeShell(context, "dumpsys window")

    fun readDisplaySize(context: Context): WirelessAdbWireClient.ShellResult = executeShell(context, "wm size")

    /** Executes an arbitrary shell command from Nexo's authenticated loopback ADB CLI bridge. */
    fun executeBridgeShell(
        context: Context,
        command: String,
        execOut: Boolean = false,
    ): WirelessAdbWireClient.ShellResult {
        if (command.isBlank() || command.length > 16_384 || '\u0000' in command) {
            return WirelessAdbWireClient.ShellResult.failed("ADB_INVALID_COMMAND")
        }
        return if (execOut) {
            withConnection(context, ::failed) { current, client ->
                val result = client.execOut(command, 8 * 1024 * 1024) { !current.isRevoked }
                if (current.isRevoked) failed(ConnectionResult.Revoked) else result
            }
        } else {
            executeShell(context, command, input = false)
        }
    }

    fun captureScreenshot(context: Context): WirelessAdbWireClient.ShellResult =
        withConnection(context, ::failed) { current, client ->
            val result = client.execOut("screencap -p", MAX_SCREENSHOT_BYTES) { !current.isRevoked }
            if (current.isRevoked) failed(ConnectionResult.Revoked) else result
        }

    /**
     * Launches `NexoPrivilegedServerMain` detached under Wireless ADB (`uid=2000`) by writing
     * the bootstrap JSON over shell_v2 stdin (`ID_STDIN` + `ID_CLOSE_STDIN`) into a `0600`
     * boot file that the daemon unlinks immediately — keeping the RPC token out of `argv`/`ps`.
     */
    fun launchPrivilegedServer(
        context: Context,
        apkPath: String,
        bootstrapJson: String,
        bootFilePath: String,
    ): WirelessAdbWireClient.ShellResult {
        if (!SAFE_PATH_REGEX.matches(apkPath) || !BOOT_FILE_REGEX.matches(bootFilePath)) {
            return WirelessAdbWireClient.ShellResult.failed("ADB_LAUNCH_INVALID_PATH")
        }
        val readyFile = "${bootFilePath}.ready"
        val command = "umask 077 && cat > '$bootFilePath' && chmod 600 '$bootFilePath' && " +
            "(CLASSPATH='$apkPath' app_process /system/bin " +
            "io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedServerMain " +
            "--boot-file '$bootFilePath' > '$readyFile' 2>&1 </dev/null &); " +
            "i=0; while [ \"\$i\" -lt 40 ]; do " +
            "if grep -qE 'NEXO_PRIV_READY:|NEXO_PRIV_ERROR:' '$readyFile' 2>/dev/null; then break; fi; " +
            "sleep 0.1; i=\$((i+1)); done; " +
            "cat '$readyFile' 2>/dev/null; rm -f '$readyFile'"
        return withConnection(context, ::failed) { current, client ->
            val result = client.shellWithInput(command, bootstrapJson.toByteArray(StandardCharsets.UTF_8)) {
                !current.isRevoked
            }
            if (current.isRevoked) failed(ConnectionResult.Revoked) else result
        }
    }

    private fun executeShell(context: Context, command: String, input: Boolean = false): WirelessAdbWireClient.ShellResult =
        withConnection(context, ::failed) { current, client ->
            val result = client.shell(command) { !current.isRevoked }
            if (current.isRevoked && (!input || result.errorCode.isNotEmpty())) {
                WirelessAdbWireClient.ShellResult.failed(ConnectionResult.Revoked.code, input && result.outcomeUnknown)
            } else result
        }

    private fun failed(reason: ConnectionResult) = WirelessAdbWireClient.ShellResult.failed(reason.code)

    private fun <T> withConnection(
        context: Context,
        failed: (ConnectionResult) -> T,
        verifyExisting: Boolean = false,
        use: (WirelessAdbSession, WirelessAdbWireClient) -> T,
    ): T {
        val current = synchronized(settingsLock) { session }
        return synchronized(lock) {
            val connection = ensureConnected(context, current, verifyExisting)
            if (connection != ConnectionResult.Connected) return@synchronized failed(connection)
            val client = current.client ?: return@synchronized failed(ConnectionResult.Revoked)
            try {
                use(current, client)
            } finally {
                if (!client.isOpen) current.closeConnection()
            }
        }
    }

    private data class ConnectionAccess(
        val guid: String?,
        val identity: WirelessAdbIdentity?,
        val enabled: Boolean,
        val failure: ConnectionResult?,
    )

    private fun connectionAccess(context: Context): ConnectionAccess {
        val currentStore = store(context)
        val guid = currentStore.deviceGuid()
        val enabled = currentStore.isEnabledByUser()
        val identity = guid?.let { currentStore.loadIdentity() }
        val failure = when {
            guid == null -> ConnectionResult.NotPaired
            !enabled -> ConnectionResult.Disabled
            LocalNetworkPermission.accessState(context) == LocalNetworkPermission.AccessState.DENIED ->
                ConnectionResult.LocalNetworkPermissionRequired
            identity == null -> ConnectionResult.IdentityUnavailable
            else -> null
        }
        return ConnectionAccess(guid, identity, enabled, failure)
    }

    private fun ensureConnected(
        context: Context,
        current: WirelessAdbSession,
        verifyExisting: Boolean,
    ): ConnectionResult {
        val access = synchronized(settingsLock) {
            if (current.isRevoked) return ConnectionResult.Revoked
            connectionAccess(context)
        }
        access.failure?.let {
            current.closeConnection()
            return it
        }
        return current.ensureConnection(verifyExisting) {
            val endpoint = discoverLocalAdbEndpoint(context, current, ADB_CONNECT_SERVICE, requireNotNull(access.guid))
                ?: return@ensureConnection if (current.isRevoked) ConnectionResult.Revoked else ConnectionResult.NotDiscovered
            val connected = runCatching {
                WirelessAdbWireClient.connect(endpoint.port, requireNotNull(access.identity), openSocket(current))
            }.getOrNull() ?: run {
                current.closeConnection()
                return@ensureConnection if (current.isRevoked) ConnectionResult.Revoked else ConnectionResult.ConnectionFailed
            }
            current.verifyAndPublish(connected)
        }
    }

    private fun revokeSession() {
        lastKnownCanAttempt = false
        session.revoke()
        session = newSession()
        NexoPrivilegedServerClient.default().revokeTier(PrivilegedTier.TIER_2_WIRELESS_ADB, "wireless_adb_revoked")
    }

    private fun newSession() = WirelessAdbSession(::notifyConnectionChanged)

    private fun notifyConnectionChanged() = mutableConnectionChanges.update { it + 1 }

    private fun openSocket(current: WirelessAdbSession): Socket {
        val socket = Socket()
        if (current.trackTransport { runCatching { socket.close() } }) return socket
        socket.close()
        throw SocketException(ConnectionResult.Revoked.code)
    }

    private fun store(context: Context): WirelessAdbIdentityStore {
        identityStore?.let { return it }
        return synchronized(settingsLock) {
            identityStore ?: WirelessAdbIdentityStore(context.applicationContext).also {
                identityStore = it
            }
        }
    }

    private fun isAllowedInputCommand(command: String): Boolean {
        val tap = Regex("input tap [0-9]{1,5} [0-9]{1,5}")
        val swipe = Regex("input swipe [0-9]{1,5} [0-9]{1,5} [0-9]{1,5} [0-9]{1,5} [0-9]{1,4}")
        val key = Regex("input keyevent (3|4|66|187|279)")
        return command in setOf("cmd statusbar expand-notifications", "cmd statusbar expand-settings") ||
            tap.matches(command) || swipe.matches(command) || key.matches(command)
    }

    private fun discoverLocalAdbEndpoint(
        context: Context,
        current: WirelessAdbSession,
        serviceType: String,
        pairedDeviceGuid: String? = null,
    ): LocalAdbEndpoint? {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return null
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicastLock = runCatching { wifi?.createMulticastLock("nexo-wireless-adb")?.apply { acquire() } }.getOrNull()
        val result = AtomicReference<LocalAdbEndpoint?>(null)
        val finished = AtomicBoolean(false)
        val done = CountDownLatch(1)
        lateinit var listener: NsdManager.DiscoveryListener

        fun resolve(info: NsdServiceInfo) {
            runCatching {
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        val host = serviceInfo.host ?: return
                        if ((pairedDeviceGuid == null || WirelessAdbEndpointPolicy.serviceMatchesDeviceGuid(
                                serviceInfo.serviceName, pairedDeviceGuid,
                            )) && serviceInfo.port in 1..65535 && isLocalAddress(host) &&
                            result.compareAndSet(null, LocalAdbEndpoint(serviceInfo.port))) {
                            done.countDown()
                        }
                    }
                })
            }
        }

        listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                if (finished.compareAndSet(false, true)) done.countDown()
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType.trimEnd('.') == serviceType &&
                    (pairedDeviceGuid == null || WirelessAdbEndpointPolicy.serviceMatchesDeviceGuid(
                        serviceInfo.serviceName,
                        pairedDeviceGuid,
                    ))) {
                    resolve(serviceInfo)
                }
            }
        }

        val wakeDiscovery: () -> Unit = { done.countDown() }
        return try {
            if (!current.trackTransport(wakeDiscovery)) return null
            nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
            done.await(DISCOVERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (current.isRevoked) null else result.get()
        } catch (_: Exception) {
            null
        } finally {
            current.releaseTransport(wakeDiscovery)
            finished.set(true)
            runCatching { nsd.stopServiceDiscovery(listener) }
            runCatching { multicastLock?.release() }
        }
    }

    private fun isLocalAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress) return true
        return runCatching {
            NetworkInterface.getNetworkInterfaces().toList().any { network ->
            network.isUp && network.inetAddresses.asSequence().any { it == address }
            }
        }.getOrDefault(false)
    }

    private data class LocalAdbEndpoint(val port: Int)

    data class ConnectionSnapshot(
        val paired: Boolean,
        val enabled: Boolean,
        val connected: Boolean,
        val unavailableReason: ConnectionResult?,
    ) {
        val canAttempt: Boolean get() = unavailableReason == null
    }

    enum class ConnectionResult(val code: String) {
        Connected("CONNECTED"),
        Revoked("WIRELESS_ADB_REVOKED"),
        Disabled("WIRELESS_ADB_DISABLED"),
        NotPaired("WIRELESS_ADB_NOT_PAIRED"),
        IdentityUnavailable("WIRELESS_ADB_IDENTITY_UNAVAILABLE"),
        LocalNetworkPermissionRequired("LOCAL_NETWORK_PERMISSION_REQUIRED"),
        NotDiscovered("WIRELESS_ADB_SERVICE_NOT_FOUND"),
        ConnectionFailed("WIRELESS_ADB_CONNECTION_FAILED"),
    }

    private const val ADB_CONNECT_SERVICE = "_adb-tls-connect._tcp"
    private const val ADB_PAIRING_SERVICE = "_adb-tls-pairing._tcp"
    private const val DISCOVERY_TIMEOUT_MS = 5_000L
    private const val MAX_SCREENSHOT_BYTES = 12 * 1024 * 1024
    private const val MAX_INPUT_TEXT_CHARS = 4_000
    private val SAFE_PATH_REGEX = Regex("/[A-Za-z0-9_./+=-]{1,512}")
    private val BOOT_FILE_REGEX = Regex("/data/local/tmp/nexo_priv_boot_[A-Za-z0-9_-]{1,64}\\.json")
}
