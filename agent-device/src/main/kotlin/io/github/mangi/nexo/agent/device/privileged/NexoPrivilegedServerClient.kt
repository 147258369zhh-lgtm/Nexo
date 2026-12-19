package io.github.mangi.nexo.agent.device.privileged

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime
import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionStage
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcOp
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcRequest
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcResponse
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcTransport
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedServerHealth
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedServerState
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier
import io.github.zhh_lgtm.nexo.kernel.api.capabilitiesFor
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class PrivilegedDaemonLaunchResult(
    val ok: Boolean,
    val readyInfo: PrivilegedReadyInfo? = null,
    val process: java.lang.Process? = null,
    val errorCode: String = "",
    val errorMessage: String = "",
)

fun interface PrivilegedDaemonLauncher {
    fun launch(context: Context?, config: PrivilegedBootstrapConfig): PrivilegedDaemonLaunchResult
}

/**
 * Single-flight lazy manager for `NexoPrivilegedServerMain` (Tier 1 Root `uid=0` or
 * Tier 2 Wireless ADB `uid=2000`). Supports instant revocation and clean degradation
 * to `DEGRADED_SHELL_FALLBACK` on launch or transport drop.
 */
class NexoPrivilegedServerClient(
    private val rootAvailable: () -> Boolean = { RootAccess.isGranted },
    private val wirelessAdbAvailable: (Context?) -> Boolean = { ctx ->
        ctx?.let(WirelessAdbRuntime::canAttemptConnection) == true
    },
    private val rootLauncher: PrivilegedDaemonLauncher = DefaultRootDaemonLauncher,
    private val wirelessAdbLauncher: PrivilegedDaemonLauncher = DefaultWirelessAdbDaemonLauncher,
    private val transportFactory: (PrivilegedReadyInfo) -> PrivilegedRpcTransport = ::openDefaultSocketTransport,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val tokenGenerator: () -> String = { PrivilegedRpcFraming.generateTokenHex() },
    private val retryCooldownMs: Long = DEFAULT_RETRY_COOLDOWN_MS,
    private val clientUidProvider: () -> Int = { runCatching { Process.myUid() }.getOrDefault(-1) },
    private val clientPidProvider: () -> Int = { runCatching { Process.myPid() }.getOrDefault(-1) },
) : AutoCloseable {

    private val lifecycleLock = Any()
    private val requestCounter = AtomicLong(0L)
    private val launchCounter = AtomicInteger(0)
    private val mutableHealth = MutableStateFlow(PrivilegedServerHealth())
    private val revokedTiers: MutableSet<PrivilegedTier> = mutableSetOf()
    private val lastFailureMsByTier: MutableMap<PrivilegedTier, Long> = mutableMapOf()

    val health: StateFlow<PrivilegedServerHealth> = mutableHealth.asStateFlow()

    @Volatile private var activeTransport: PrivilegedRpcTransport? = null
    @Volatile private var activeProcess: java.lang.Process? = null
    @Volatile private var activeToken: String? = null

    val hasActiveTokenForTesting: Boolean
        get() = !activeToken.isNullOrEmpty()

    fun currentHealth(): PrivilegedServerHealth = mutableHealth.value

    fun isTierRevoked(tier: PrivilegedTier): Boolean = synchronized(lifecycleLock) {
        tier in revokedTiers
    }

    fun revokedTiers(): Set<PrivilegedTier> = synchronized(lifecycleLock) {
        revokedTiers.toSet()
    }

    internal fun isTierAvailableForRouting(tier: PrivilegedTier, context: Context? = null): Boolean = when (tier) {
        PrivilegedTier.TIER_1_ROOT -> rootAvailable() && !isTierRevoked(PrivilegedTier.TIER_1_ROOT)
        PrivilegedTier.TIER_2_WIRELESS_ADB -> wirelessAdbAvailable(context) && !isTierRevoked(PrivilegedTier.TIER_2_WIRELESS_ADB)
        PrivilegedTier.TIER_3_ACCESSIBILITY -> false
    }

    internal fun isInRetryCooldown(tier: PrivilegedTier): Boolean = synchronized(lifecycleLock) {
        if (retryCooldownMs <= 0L) return@synchronized false
        val lastFail = lastFailureMsByTier[tier] ?: return@synchronized false
        clockMs() - lastFail < retryCooldownMs
    }

    internal fun canAttemptConnection(context: Context?): Boolean = synchronized(lifecycleLock) {
        val current = mutableHealth.value
        val transport = activeTransport
        if (current.isConnected && transport != null && transport.isOpen && current.tier !in revokedTiers) {
            return@synchronized true
        }
        val desiredTier = selectEligibleTierLocked(context) ?: return@synchronized false
        val lastFail = lastFailureMsByTier[desiredTier] ?: 0L
        !(current.state == PrivilegedServerState.DEGRADED_SHELL_FALLBACK &&
            current.tier == desiredTier &&
            retryCooldownMs > 0L &&
            lastFail > 0L &&
            clockMs() - lastFail < retryCooldownMs)
    }

    fun activeTier(context: Context? = null): PrivilegedTier {
        val current = mutableHealth.value
        if (current.isConnected && current.tier.isPrivilegedDaemonCapable && !isTierRevoked(current.tier)) {
            return current.tier
        }
        return when {
            rootAvailable() && !isTierRevoked(PrivilegedTier.TIER_1_ROOT) -> PrivilegedTier.TIER_1_ROOT
            wirelessAdbAvailable(context) && !isTierRevoked(PrivilegedTier.TIER_2_WIRELESS_ADB) -> PrivilegedTier.TIER_2_WIRELESS_ADB
            else -> PrivilegedTier.TIER_3_ACCESSIBILITY
        }
    }

    fun onTierGranted(tier: PrivilegedTier) {
        if (!tier.isPrivilegedDaemonCapable) return
        synchronized(lifecycleLock) {
            revokedTiers.remove(tier)
            lastFailureMsByTier.remove(tier)
            val prev = mutableHealth.value
            if (prev.state in setOf(
                    PrivilegedServerState.REVOKED,
                    PrivilegedServerState.DEGRADED_SHELL_FALLBACK,
                    PrivilegedServerState.FAILED,
                )
            ) {
                mutableHealth.value = PrivilegedServerHealth(
                    state = PrivilegedServerState.STOPPED,
                    launchCount = prev.launchCount,
                    revokedTiers = revokedTiers.toSet(),
                )
            } else {
                mutableHealth.value = prev.copy(revokedTiers = revokedTiers.toSet())
            }
        }
    }

    fun onPrivilegeGranted() {
        synchronized(lifecycleLock) {
            revokedTiers.clear()
            lastFailureMsByTier.clear()
            val prev = mutableHealth.value
            if (prev.state in setOf(
                    PrivilegedServerState.REVOKED,
                    PrivilegedServerState.DEGRADED_SHELL_FALLBACK,
                    PrivilegedServerState.FAILED,
                )
            ) {
                mutableHealth.value = PrivilegedServerHealth(
                    state = PrivilegedServerState.STOPPED,
                    launchCount = prev.launchCount,
                    revokedTiers = emptySet(),
                )
            } else {
                mutableHealth.value = prev.copy(revokedTiers = emptySet())
            }
        }
    }

    fun ensureConnected(context: Context?): PrivilegedServerHealth = synchronized(lifecycleLock) {
        val existing = mutableHealth.value
        val existingTransport = activeTransport
        if (existing.isConnected && existingTransport != null && existingTransport.isOpen && existing.tier !in revokedTiers) {
            return existing
        }
        val desiredTier = selectEligibleTierLocked(context) ?: run {
            cleanupTransportLocked()
            val anyRequestedRevoked = (rootAvailable() && PrivilegedTier.TIER_1_ROOT in revokedTiers) ||
                (wirelessAdbAvailable(context) && PrivilegedTier.TIER_2_WIRELESS_ADB in revokedTiers) ||
                existing.state == PrivilegedServerState.REVOKED
            val nextState = if (anyRequestedRevoked) PrivilegedServerState.REVOKED else PrivilegedServerState.STOPPED
            val terminal = PrivilegedServerHealth(
                state = nextState,
                tier = PrivilegedTier.TIER_3_ACCESSIBILITY,
                lastError = if (nextState == PrivilegedServerState.REVOKED) existing.lastError.ifBlank { "revoked" } else "",
                launchCount = existing.launchCount,
                revokedTiers = revokedTiers.toSet(),
            )
            mutableHealth.value = terminal
            return terminal
        }
        val lastFail = lastFailureMsByTier[desiredTier] ?: 0L
        if (existing.state == PrivilegedServerState.DEGRADED_SHELL_FALLBACK &&
            existing.tier == desiredTier &&
            retryCooldownMs > 0L &&
            lastFail > 0L &&
            clockMs() - lastFail < retryCooldownMs
        ) {
            return existing
        }
        cleanupTransportLocked()
        val attempt = launchCounter.incrementAndGet()
        mutableHealth.value = existing.copy(
            state = PrivilegedServerState.STARTING,
            tier = desiredTier,
            launchCount = attempt,
            lastError = "",
            revokedTiers = revokedTiers.toSet(),
        )
        val token = tokenGenerator()
        val config = PrivilegedBootstrapConfig(
            token = token,
            socketName = "nexo_priv_${clientPidProvider()}_${attempt}_${token.take(8)}",
            expectedClientUid = clientUidProvider(),
            parentPid = clientPidProvider(),
        )
        val launcher = if (desiredTier == PrivilegedTier.TIER_1_ROOT) rootLauncher else wirelessAdbLauncher
        val launched = runCatching { launcher.launch(context, config) }.getOrElse { failure ->
            PrivilegedDaemonLaunchResult(
                ok = false,
                errorCode = "LAUNCH_EXCEPTION",
                errorMessage = failure.message ?: failure.javaClass.simpleName,
            )
        }
        if (!launched.ok || launched.readyInfo == null) {
            val code = launched.errorCode.ifBlank { "LAUNCH_FAILED" }
            return degradeLocked(desiredTier, code, attempt)
        }
        activeProcess = launched.process
        val transport = runCatching { transportFactory(launched.readyInfo) }.getOrElse { failure ->
            return degradeLocked(desiredTier, "CONNECT_FAILED:${failure.javaClass.simpleName}", attempt)
        }
        activeTransport = transport
        activeToken = token
        val pingReq = PrivilegedRpcRequest(
            requestId = nextRequestId(),
            op = PrivilegedRpcOp.PING,
            token = token,
            timeoutMs = 3_000L,
        )
        val pingResp = runCatching { transport.send(pingReq) }.getOrNull()
        if (pingResp == null || !pingResp.ok) {
            return degradeLocked(desiredTier, pingResp?.code?.ifBlank { "PING_FAILED" } ?: "PING_FAILED", attempt)
        }
        val verifiedTier = PrivilegedTier.fromUid(pingResp.uid)
            ?: launched.readyInfo.tier.takeIf { it.isPrivilegedDaemonCapable }
            ?: desiredTier
        lastFailureMsByTier.remove(verifiedTier)
        val now = clockMs()
        val connected = PrivilegedServerHealth(
            state = PrivilegedServerState.CONNECTED,
            tier = verifiedTier,
            uid = if (pingResp.uid >= 0) pingResp.uid else launched.readyInfo.uid,
            pid = launched.readyInfo.pid,
            transport = transport.transportName.ifBlank { launched.readyInfo.transport },
            capabilities = capabilitiesFor(verifiedTier),
            connectedSinceMs = now,
            lastHeartbeatMs = now,
            lastError = "",
            launchCount = attempt,
            revokedTiers = revokedTiers.toSet(),
        )
        mutableHealth.value = connected
        connected
    }

    private fun selectEligibleTierLocked(context: Context?): PrivilegedTier? = when {
        rootAvailable() && PrivilegedTier.TIER_1_ROOT !in revokedTiers -> PrivilegedTier.TIER_1_ROOT
        wirelessAdbAvailable(context) && PrivilegedTier.TIER_2_WIRELESS_ADB !in revokedTiers -> PrivilegedTier.TIER_2_WIRELESS_ADB
        else -> null
    }

    fun execute(
        context: Context?,
        op: PrivilegedRpcOp,
        params: Map<String, String> = emptyMap(),
        timeoutMs: Long = PrivilegedRpcRequest.DEFAULT_TIMEOUT_MS,
    ): PrivilegedRpcResponse {
        val current = ensureConnected(context)
        val reqId = nextRequestId()
        if (!current.isConnected) {
            return PrivilegedRpcResponse(
                requestId = reqId,
                ok = false,
                code = when (current.state) {
                    PrivilegedServerState.REVOKED -> "SERVER_REVOKED"
                    PrivilegedServerState.DEGRADED_SHELL_FALLBACK -> "DEGRADED_SHELL_FALLBACK"
                    else -> "SERVER_UNAVAILABLE"
                },
                message = current.lastError.ifBlank { "Privileged server unavailable" },
            )
        }
        val (transport, token) = synchronized(lifecycleLock) {
            val t = activeTransport
            val tok = activeToken
            if (t == null || !t.isOpen || tok.isNullOrEmpty()) null to null else t to tok
        }
        if (transport == null || token == null) {
            synchronized(lifecycleLock) {
                degradeLocked(current.tier, "TRANSPORT_CLOSED", current.launchCount)
            }
            return PrivilegedRpcResponse(
                requestId = reqId,
                ok = false,
                code = "SERVER_DISCONNECTED",
                message = "Privileged server transport closed",
            )
        }
        val request = PrivilegedRpcRequest(
            requestId = reqId,
            op = op,
            token = token,
            params = params,
            timeoutMs = timeoutMs,
        )
        RunExecutionScope.current()?.recordDeviceExecution(
            DeviceExecutionChannel.PRIVILEGED_SERVER,
            DeviceExecutionStage.REQUEST_STARTED,
        )
        return try {
            val response = transport.send(request)
            RunExecutionScope.current()?.recordDeviceExecution(
                DeviceExecutionChannel.PRIVILEGED_SERVER,
                DeviceExecutionStage.REQUEST_ACCEPTED,
            )
            RunExecutionScope.current()?.recordDeviceExecution(
                DeviceExecutionChannel.PRIVILEGED_SERVER,
                DeviceExecutionStage.REPLY_RECEIVED,
            )
            if (op == PrivilegedRpcOp.REVOKE) {
                revoke("rpc_revoke")
            } else if (response.ok) {
                synchronized(lifecycleLock) {
                    if (mutableHealth.value.isConnected) {
                        mutableHealth.value = mutableHealth.value.copy(lastHeartbeatMs = clockMs())
                    }
                }
            }
            response
        } catch (failure: Exception) {
            synchronized(lifecycleLock) {
                if (current.tier !in revokedTiers && mutableHealth.value.state != PrivilegedServerState.REVOKED) {
                    degradeLocked(current.tier, "TRANSPORT_DROP:${failure.javaClass.simpleName}", current.launchCount)
                }
            }
            PrivilegedRpcResponse(
                requestId = reqId,
                ok = false,
                code = "SERVER_DISCONNECTED",
                message = failure.message ?: failure.javaClass.simpleName,
                outcomeUnknown = true,
            )
        }
    }

    fun heartbeat(context: Context? = null): Boolean {
        if (!mutableHealth.value.isConnected) return false
        return execute(context, PrivilegedRpcOp.HEARTBEAT, timeoutMs = 3_000L).ok
    }

    /**
     * Revokes ONLY [tier] without locking out the sibling privileged tier (e.g., revoking Tier 1
     * Root on a non-Root device leaves paired Tier 2 Wireless ADB fully usable, and disabling
     * Tier 2 Wireless ADB on a Root phone leaves Tier 1 Root untouched).
     */
    fun revokeTier(tier: PrivilegedTier, reason: String = "${tier.wireName}_revoked") {
        if (!tier.isPrivilegedDaemonCapable) return
        synchronized(lifecycleLock) {
            revokedTiers.add(tier)
            lastFailureMsByTier.remove(tier)
            val prev = mutableHealth.value
            val bothRevoked = PrivilegedTier.TIER_1_ROOT in revokedTiers &&
                PrivilegedTier.TIER_2_WIRELESS_ADB in revokedTiers
            if (prev.tier == tier) {
                activeToken = null
                cleanupTransportLocked()
                mutableHealth.value = PrivilegedServerHealth(
                    state = PrivilegedServerState.REVOKED,
                    tier = PrivilegedTier.TIER_3_ACCESSIBILITY,
                    uid = -1,
                    pid = -1,
                    transport = "",
                    capabilities = emptySet(),
                    lastError = reason,
                    launchCount = prev.launchCount,
                    revokedTiers = revokedTiers.toSet(),
                )
            } else if (bothRevoked && !prev.isConnected) {
                activeToken = null
                cleanupTransportLocked()
                mutableHealth.value = PrivilegedServerHealth(
                    state = PrivilegedServerState.REVOKED,
                    tier = PrivilegedTier.TIER_3_ACCESSIBILITY,
                    lastError = reason,
                    launchCount = prev.launchCount,
                    revokedTiers = revokedTiers.toSet(),
                )
            } else {
                mutableHealth.value = prev.copy(revokedTiers = revokedTiers.toSet())
            }
        }
    }

    /**
     * Immediately wipes the active RPC token, tears down socket/process handles without
     * spawning any new privileged command, revokes all daemon tiers, and transitions to
     * [PrivilegedServerState.REVOKED].
     */
    fun revoke(reason: String = "revoked") {
        synchronized(lifecycleLock) {
            revokedTiers.add(PrivilegedTier.TIER_1_ROOT)
            revokedTiers.add(PrivilegedTier.TIER_2_WIRELESS_ADB)
            lastFailureMsByTier.clear()
            activeToken = null
            cleanupTransportLocked()
            val prev = mutableHealth.value
            mutableHealth.value = PrivilegedServerHealth(
                state = PrivilegedServerState.REVOKED,
                tier = PrivilegedTier.TIER_3_ACCESSIBILITY,
                uid = -1,
                pid = -1,
                transport = "",
                capabilities = emptySet(),
                lastError = reason,
                launchCount = prev.launchCount,
                revokedTiers = revokedTiers.toSet(),
            )
        }
    }

    override fun close() {
        synchronized(lifecycleLock) {
            activeToken = null
            cleanupTransportLocked()
            mutableHealth.value = PrivilegedServerHealth(
                state = PrivilegedServerState.STOPPED,
                revokedTiers = revokedTiers.toSet(),
            )
        }
    }

    fun resetForTests() {
        synchronized(lifecycleLock) {
            activeToken = null
            revokedTiers.clear()
            lastFailureMsByTier.clear()
            launchCounter.set(0)
            cleanupTransportLocked()
            mutableHealth.value = PrivilegedServerHealth()
        }
    }

    private fun degradeLocked(
        tier: PrivilegedTier,
        reason: String,
        attempt: Int,
    ): PrivilegedServerHealth {
        activeToken = null
        lastFailureMsByTier[tier] = clockMs()
        cleanupTransportLocked()
        val degraded = PrivilegedServerHealth(
            state = PrivilegedServerState.DEGRADED_SHELL_FALLBACK,
            tier = tier,
            uid = -1,
            pid = -1,
            transport = "shell_fallback",
            capabilities = emptySet(),
            lastError = reason,
            launchCount = attempt,
            revokedTiers = revokedTiers.toSet(),
        )
        mutableHealth.value = degraded
        return degraded
    }

    private fun cleanupTransportLocked() {
        val transport = activeTransport
        activeTransport = null
        runCatching { transport?.close() }
        val process = activeProcess
        activeProcess = null
        if (process != null) {
            runCatching { if (process.isAlive) process.destroyForcibly() }
        }
    }

    private fun nextRequestId(): String = "priv-${requestCounter.incrementAndGet()}"

    companion object {
        private const val DEFAULT_RETRY_COOLDOWN_MS = 15_000L
        private val defaultInstance = NexoPrivilegedServerClient()

        fun default(): NexoPrivilegedServerClient = defaultInstance
    }
}

internal class SocketPrivilegedRpcTransport(
    override val transportName: String,
    private val input: InputStream,
    private val output: OutputStream,
    private val closeHandle: () -> Unit,
    private val openCheck: () -> Boolean,
) : PrivilegedRpcTransport {

    @Volatile private var closed = false

    override val isOpen: Boolean
        get() = !closed && openCheck()

    @Synchronized
    override fun send(request: PrivilegedRpcRequest): PrivilegedRpcResponse {
        if (!isOpen) throw IOException("Privileged RPC transport closed")
        val payload = PrivilegedRpcFraming.encodeRequest(request)
        PrivilegedRpcFraming.writeFrame(output, payload)
        val reply = PrivilegedRpcFraming.readFrame(input)
            ?: throw IOException("Privileged server closed connection")
        return PrivilegedRpcFraming.decodeResponse(reply)
    }

    override fun close() {
        closed = true
        runCatching { closeHandle() }
    }
}

fun openDefaultSocketTransport(readyInfo: PrivilegedReadyInfo): PrivilegedRpcTransport {
    if (readyInfo.socketName.isNotBlank()) {
        val local = runCatching {
            LocalSocket().apply {
                connect(LocalSocketAddress(readyInfo.socketName, LocalSocketAddress.Namespace.ABSTRACT))
                soTimeout = 10_000
            }
        }.getOrNull()
        if (local != null) {
            return SocketPrivilegedRpcTransport(
                transportName = "local_abstract",
                input = local.inputStream,
                output = local.outputStream,
                closeHandle = { local.close() },
                openCheck = { local.isConnected },
            )
        }
    }
    if (readyInfo.tcpPort in 1..65535) {
        val socket = Socket()
        socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), readyInfo.tcpPort), 2_500)
        socket.soTimeout = 10_000
        socket.tcpNoDelay = true
        return SocketPrivilegedRpcTransport(
            transportName = "loopback_tcp",
            input = socket.getInputStream(),
            output = socket.getOutputStream(),
            closeHandle = { socket.close() },
            openCheck = { socket.isConnected && !socket.isClosed },
        )
    }
    throw IOException("No reachable privileged server transport")
}

private object DefaultRootDaemonLauncher : PrivilegedDaemonLauncher {
    override fun launch(context: Context?, config: PrivilegedBootstrapConfig): PrivilegedDaemonLaunchResult {
        val apkPath = context?.applicationInfo?.sourceDir.orEmpty()
        if (apkPath.isBlank() || apkPath.any { it == '\'' || it == '\n' || it == '\r' || it == '\u0000' }) {
            return PrivilegedDaemonLaunchResult(false, errorCode = "APK_PATH_UNAVAILABLE")
        }
        val lifetime = RootAccess.executionLifetime
        if (lifetime.isRevoked) return PrivilegedDaemonLaunchResult(false, errorCode = "ROOT_REVOKED")
        val cmd = "CLASSPATH='$apkPath' exec app_process /system/bin " +
            "io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedServerMain"
        val process = runCatching {
            ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        }.getOrElse {
            return PrivilegedDaemonLaunchResult(false, errorCode = "ROOT_START_FAILED", errorMessage = it.message.orEmpty())
        }
        if (!lifetime.register(process)) {
            runCatching { process.destroyForcibly() }
            return PrivilegedDaemonLaunchResult(false, errorCode = "ROOT_REVOKED")
        }
        return try {
            val bootstrap = (PrivilegedRpcFraming.encodeBootstrapConfig(config) + "\n")
                .toByteArray(StandardCharsets.UTF_8)
            process.outputStream.write(bootstrap)
            process.outputStream.flush()
            process.outputStream.close()
            val reader = BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8))
            val pool = Executors.newSingleThreadExecutor()
            val ready = try {
                pool.submit(Callable<PrivilegedReadyInfo?> {
                    repeat(32) {
                        val line = reader.readLine() ?: return@Callable null
                        PrivilegedRpcFraming.parseReadyLine(line)?.let { return@Callable it }
                        if (line.contains(PrivilegedRpcFraming.ERROR_PREFIX)) return@Callable null
                    }
                    null
                }).get(5_000L, TimeUnit.MILLISECONDS)
            } finally {
                pool.shutdownNow()
            }
            if (ready == null) {
                lifetime.unregister(process)
                runCatching { process.destroyForcibly() }
                return PrivilegedDaemonLaunchResult(false, errorCode = "ROOT_READY_TIMEOUT")
            }
            thread(name = "nexo-priv-root-drain", isDaemon = true) {
                runCatching {
                    while (reader.readLine() != null) { /* drain stdout */ }
                }
                lifetime.unregister(process)
            }
            PrivilegedDaemonLaunchResult(ok = true, readyInfo = ready, process = process)
        } catch (t: Throwable) {
            lifetime.unregister(process)
            runCatching { process.destroyForcibly() }
            PrivilegedDaemonLaunchResult(false, errorCode = "ROOT_LAUNCH_ERROR", errorMessage = t.message.orEmpty())
        }
    }
}

private object DefaultWirelessAdbDaemonLauncher : PrivilegedDaemonLauncher {
    override fun launch(context: Context?, config: PrivilegedBootstrapConfig): PrivilegedDaemonLaunchResult {
        val ctx = context ?: return PrivilegedDaemonLaunchResult(false, errorCode = "CONTEXT_UNAVAILABLE")
        val apkPath = ctx.applicationInfo?.sourceDir.orEmpty()
        if (apkPath.isBlank()) return PrivilegedDaemonLaunchResult(false, errorCode = "APK_PATH_UNAVAILABLE")
        val bootFile = "/data/local/tmp/nexo_priv_boot_${System.nanoTime()}.json"
        val res = WirelessAdbRuntime.launchPrivilegedServer(
            context = ctx,
            apkPath = apkPath,
            bootstrapJson = PrivilegedRpcFraming.encodeBootstrapConfig(config),
            bootFilePath = bootFile,
        )
        if (!res.ok) {
            return PrivilegedDaemonLaunchResult(
                ok = false,
                errorCode = res.errorCode.ifBlank { "ADB_LAUNCH_FAILED" },
                errorMessage = res.outputText().take(200),
            )
        }
        val ready = res.outputText().lineSequence().firstNotNullOfOrNull(PrivilegedRpcFraming::parseReadyLine)
            ?: return PrivilegedDaemonLaunchResult(false, errorCode = "ADB_READY_MISSING")
        return PrivilegedDaemonLaunchResult(ok = true, readyInfo = ready, process = null)
    }
}
