package io.github.mangi.nexo.agent.plugin2

import android.content.ComponentCallbacks2
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class ResidentDaemonState(val wireValue: String) {
    RUNNING("running"),
    IDLE("idle"),
    STOPPED("stopped"),
    CIRCUIT_OPEN("circuit_open"),
}

data class ResidentStatus(
    val pluginId: String,
    val state: ResidentDaemonState,
    val pid: Long? = null,
    val lastActiveAt: Long = 0L,
    val restartCount: Int = 0,
    val callCount: Long = 0L,
    val lastError: String? = null,
)

open class ResidentDaemonLaunchException(
    message: String,
    val code: String = "RESIDENT_DAEMON_LAUNCH_FAILED",
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

class ResidentDaemonCircuitOpenException(
    pluginId: String,
    restartCount: Int,
) : ResidentDaemonLaunchException(
    "常驻插件 $pluginId 连续异常重启 $restartCount 次，已触发熔断保护",
    "RESIDENT_CIRCUIT_OPEN",
)

data class ResidentDaemonLaunchSpec(
    val record: Plugin2Record,
    val runtime: Plugin2RuntimeRef,
    val stagedCodeDir: File,
    val dataDir: File,
    val requireRootless: Boolean,
    val isolateFromHostStorage: Boolean,
    val restrictDirectNetwork: Boolean,
    val daemonToken: String,
    val bridgeUrl: String,
    val bridgeProxyUrl: String,
    val bridgeToken: String,
    val env: Map<String, String>,
)

interface ResidentDaemonSession : AutoCloseable {
    val pid: Long?
    val daemonToken: String
    val isAlive: Boolean
    suspend fun sendRpc(request: JSONObject, timeoutMs: Long): JSONObject
    suspend fun ping(timeoutMs: Long = 3_000L): Boolean
}

fun interface ResidentDaemonLauncher {
    suspend fun launch(spec: ResidentDaemonLaunchSpec): ResidentDaemonSession
}

/**
 * Manages zero-cold-start resident Python/Node plugin daemons (`manifest.runtime.resident == true`):
 * - Per-daemon ephemeral 256-bit Bearer / X-Nexo-Plugin-Token reverse host bridge
 * - Health check (`plugin.ping`), exponential backoff auto-restart, and 3-in-5m crash circuit breaker
 * - Configurable idle TTL eviction (default 15 min) + active slot cap (default 3) for RAM protection
 * - Memory-trim eviction (`evictIdle` / `evictAll` / `onTrimMemory`) and clean shutdown on disable/uninstall
 */
class Plugin2ResidentDaemonPool(
    private val cacheRootProvider: () -> File,
    private val dataDirProvider: (pluginId: String) -> File,
    private val preferencesProvider: (record: Plugin2Record, isolatedExport: Boolean) -> JSONObject,
    private val launcherProvider: () -> ResidentDaemonLauncher,
    private val appendLog: (pluginId: String, level: String, message: String) -> Unit = { _, _, _ -> },
    private val verifyCurrent: (Plugin2Record) -> Unit = {},
    private val defaultRootlessForTrusted: Boolean = true,
    private val networkUrlValidator: (Plugin2Record, String) -> Unit = UbuntuPluginSubprocessBackend::defaultThirdPartyNetworkValidator,
    private val maxActiveSlots: Int = DEFAULT_MAX_ACTIVE_SLOTS,
    private val idleTtlMs: Long = DEFAULT_IDLE_TTL_MS,
    private val maxRestartsInWindow: Int = DEFAULT_MAX_RESTARTS_IN_WINDOW,
    private val crashWindowMs: Long = DEFAULT_CRASH_WINDOW_MS,
    private val baseBackoffMs: Long = DEFAULT_BASE_BACKOFF_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    private val pingIntervalMs: Long = DEFAULT_PING_INTERVAL_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val delayFn: suspend (Long) -> Unit = ::delay,
) {
    private val rpcSeq = AtomicInteger(1)
    private val poolMutex = Mutex()
    private val slots = ConcurrentHashMap<String, DaemonSlot>()
    private val trackers = ConcurrentHashMap<String, RestartTracker>()
    private val _statusFlow = MutableStateFlow<Map<String, ResidentStatus>>(emptyMap())
    val statusFlow: StateFlow<Map<String, ResidentStatus>> = _statusFlow.asStateFlow()

    private class DaemonSlot(
        val pluginId: String,
        val installStamp: String,
        val session: ResidentDaemonSession,
        val reverseBridge: Plugin2ReverseHostBridge,
        val stagingRoot: File,
        val activeBridgeRef: AtomicReference<suspend (String, JSONObject) -> JSONObject>,
        @Volatile var lastActiveAt: Long,
        @Volatile var lastHealthCheckAt: Long,
    ) {
        val callMutex = Mutex()
        val callCount = AtomicLong(0L)
        @Volatile var inFlight: Boolean = false

        fun dispose() {
            runCatching { session.close() }
            runCatching { reverseBridge.close() }
            runCatching { stagingRoot.deleteRecursively() }
        }
    }

    private class RestartTracker {
        val recentCrashTimestamps = ArrayDeque<Long>()
        var totalRestarts: Int = 0
        var circuitOpenUntilMs: Long = 0L
        var lastError: String? = null

        @Synchronized
        fun prune(now: Long, windowMs: Long, maxRestarts: Int) {
            val cutoff = now - windowMs
            while (recentCrashTimestamps.isNotEmpty() && recentCrashTimestamps.first() < cutoff) {
                recentCrashTimestamps.removeFirst()
            }
            if (recentCrashTimestamps.size < maxRestarts && now >= circuitOpenUntilMs) {
                circuitOpenUntilMs = 0L
            }
        }

        @Synchronized
        fun isCircuitOpen(now: Long, windowMs: Long, maxRestarts: Int): Boolean {
            prune(now, windowMs, maxRestarts)
            return recentCrashTimestamps.size >= maxRestarts || (circuitOpenUntilMs > 0L && now < circuitOpenUntilMs)
        }

        @Synchronized
        fun recordFailure(now: Long, windowMs: Long, maxRestarts: Int, error: String?): Int {
            prune(now, windowMs, maxRestarts)
            recentCrashTimestamps.addLast(now)
            totalRestarts++
            lastError = error?.take(160)
            if (recentCrashTimestamps.size >= maxRestarts) {
                circuitOpenUntilMs = now + windowMs
            }
            return recentCrashTimestamps.size
        }

        @Synchronized
        fun snapshot(now: Long, windowMs: Long, maxRestarts: Int): Triple<Boolean, Int, String?> {
            val open = isCircuitOpen(now, windowMs, maxRestarts)
            return Triple(open, totalRestarts, lastError)
        }
    }

    fun activeCount(): Int = slots.size

    fun statusFor(pluginId: String, nowMs: Long = clockMs()): ResidentStatus {
        val tracker = trackers[pluginId]
        val (circuitOpen, restarts, lastErr) = tracker?.snapshot(nowMs, crashWindowMs, maxRestartsInWindow)
            ?: Triple(false, 0, null)
        val slot = slots[pluginId]
        if (slot != null && slot.session.isAlive) {
            val state = if (slot.inFlight || (nowMs - slot.lastActiveAt) < ACTIVE_WINDOW_MS) {
                ResidentDaemonState.RUNNING
            } else {
                ResidentDaemonState.IDLE
            }
            return ResidentStatus(
                pluginId = pluginId,
                state = state,
                pid = slot.session.pid,
                lastActiveAt = slot.lastActiveAt,
                restartCount = restarts,
                callCount = slot.callCount.get(),
                lastError = lastErr,
            )
        }
        return ResidentStatus(
            pluginId = pluginId,
            state = if (circuitOpen) ResidentDaemonState.CIRCUIT_OPEN else ResidentDaemonState.STOPPED,
            pid = null,
            lastActiveAt = slot?.lastActiveAt ?: 0L,
            restartCount = restarts,
            callCount = slot?.callCount?.get() ?: 0L,
            lastError = lastErr,
        )
    }

    fun statusSnapshot(nowMs: Long = clockMs()): Map<String, ResidentStatus> {
        val ids = (slots.keys + trackers.keys).toSet()
        return ids.associateWith { statusFor(it, nowMs) }
    }

    suspend fun ping(pluginId: String, timeoutMs: Long = 3_000L): Boolean {
        val slot = slots[pluginId] ?: return false
        if (!slot.session.isAlive) return false
        return slot.callMutex.withLock {
            val ok = runCatching { slot.session.ping(timeoutMs) }.getOrDefault(false)
            if (ok) {
                slot.lastHealthCheckAt = clockMs()
            }
            ok
        }
    }

    suspend fun invoke(
        invocation: Plugin2BackendInvocation,
        hostBridge: suspend (method: String, params: JSONObject) -> JSONObject,
    ): JSONObject = withContext(Dispatchers.IO) {
        val record = invocation.record
        val runtime = invocation.runtime
        require(runtime.resident && !invocation.isolatedExport) {
            "仅非隔离的常驻运行时允许进入 ResidentDaemonPool"
        }
        verifyCurrent(record)
        evictIdle()

        val tracker = trackers.getOrPut(record.id) { RestartTracker() }
        var attempts = 0
        while (true) {
            val now = clockMs()
            if (tracker.isCircuitOpen(now, crashWindowMs, maxRestartsInWindow)) {
                publishStatuses(now)
                throw ResidentDaemonCircuitOpenException(record.id, maxRestartsInWindow)
            }
            val slot = acquireOrLaunchSlot(record, runtime, hostBridge, tracker)
            val rpcId = rpcSeq.getAndIncrement()
            val preferences = preferencesProvider(record, false)
            val rpcEnvelope = UbuntuPluginSubprocessBackend.buildRpcRequest(
                id = rpcId,
                handler = invocation.handler,
                args = invocation.args,
                preferences = preferences,
            )
            try {
                val reply = slot.callMutex.withLock {
                    slot.inFlight = true
                    slot.reverseBridge.clearEscalatedFailure()
                    slot.activeBridgeRef.set(hostBridge)
                    slot.lastActiveAt = clockMs()
                    publishStatuses()
                    try {
                        verifyCurrent(record)
                        slot.session.sendRpc(rpcEnvelope, invocation.timeoutMs)
                    } finally {
                        slot.inFlight = false
                        slot.lastActiveAt = clockMs()
                        publishStatuses()
                    }
                }
                slot.reverseBridge.consumeEscalatedFailure()?.let { throw it }
                if (reply.has("error") && !reply.isNull("error")) {
                    val errObj = reply.optJSONObject("error")
                    val errMsg = errObj?.optString("message")?.takeIf(String::isNotBlank)
                        ?: reply.opt("error")?.toString().orEmpty().ifBlank { "PLUGIN2_RPC_ERROR" }
                    error(errMsg)
                }
                slot.callCount.incrementAndGet()
                slot.lastHealthCheckAt = clockMs()
                publishStatuses()
                return@withContext normalizePlugin2RpcResult(reply.opt("result"))
            } catch (suspended: RunSuspendedForApprovalException) {
                throw suspended
            } catch (timeout: TimeoutCancellationException) {
                slot.reverseBridge.consumeEscalatedFailure()?.let { throw it }
                throw Plugin2InvocationDenied("常驻插件执行超时（${invocation.timeoutMs}ms）", "PLUGIN2_TIMEOUT")
            } catch (cancelled: CancellationException) {
                slot.reverseBridge.consumeEscalatedFailure()?.let { throw it }
                throw cancelled
            } catch (denied: Plugin2InvocationDenied) {
                slot.reverseBridge.consumeEscalatedFailure()?.let { throw it }
                throw denied
            } catch (failure: Throwable) {
                slot.reverseBridge.consumeEscalatedFailure()?.let { throw it }
                val isTransportCrash = failure is IOException || !slot.session.isAlive
                if (!isTransportCrash) {
                    throw failure
                }
                evictSlot(record.id, expected = slot)
                val failNow = clockMs()
                val crashes = tracker.recordFailure(failNow, crashWindowMs, maxRestartsInWindow, failure.message)
                appendLog(record.id, "WARN", "常驻进程异常中断（第 $crashes/$maxRestartsInWindow 次）：${failure.message}")
                publishStatuses(failNow)
                if (crashes >= maxRestartsInWindow) {
                    throw ResidentDaemonCircuitOpenException(record.id, crashes)
                }
                val backoff = computeBackoffMs(crashes)
                delayFn(backoff)
                attempts++
                if (attempts > maxRestartsInWindow) {
                    throw ResidentDaemonLaunchException("常驻插件重启重试耗尽：${failure.message}", "RESIDENT_RESTART_EXHAUSTED", failure)
                }
            }
        }
        @Suppress("UNREACHABLE_CODE")
        error("Unreachable")
    }

    suspend fun evictIdle(nowMs: Long = clockMs()): List<String> {
        val victims = mutableListOf<DaemonSlot>()
        poolMutex.withLock {
            val iterator = slots.entries.iterator()
            while (iterator.hasNext()) {
                val (_, slot) = iterator.next()
                val expired = !slot.inFlight && (nowMs - slot.lastActiveAt) >= idleTtlMs
                val dead = !slot.inFlight && !slot.session.isAlive
                if (expired || dead) {
                    iterator.remove()
                    victims += slot
                }
            }
        }
        victims.forEach { slot ->
            slot.dispose()
            appendLog(slot.pluginId, "INFO", "常驻进程空闲回收（TTL=${idleTtlMs / 60_000}m）")
        }
        if (victims.isNotEmpty()) publishStatuses(nowMs)
        return victims.map { it.pluginId }
    }

    fun evictAll() {
        val victims = mutableListOf<DaemonSlot>()
        val keys = slots.keys.toList()
        keys.forEach { id -> slots.remove(id)?.let(victims::add) }
        victims.forEach { it.dispose() }
        publishStatuses()
    }

    fun stopPlugin(pluginId: String) {
        slots.remove(pluginId)?.dispose()
        trackers.remove(pluginId)
        publishStatuses()
    }

    fun resetCircuit(pluginId: String) {
        trackers.remove(pluginId)
        publishStatuses()
    }

    @Suppress("DEPRECATION")
    suspend fun onTrimMemory(level: Int) {
        when {
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> evictIdle()
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> evictAll()
        }
    }

    private suspend fun acquireOrLaunchSlot(
        record: Plugin2Record,
        runtime: Plugin2RuntimeRef,
        hostBridge: suspend (String, JSONObject) -> JSONObject,
        tracker: RestartTracker,
    ): DaemonSlot {
        val stamp = installStamp(record)
        val existing = slots[record.id]
        if (existing != null) {
            if (existing.installStamp == stamp && existing.session.isAlive) {
                val now = clockMs()
                val needsHealthCheck = !existing.inFlight && (now - existing.lastHealthCheckAt) >= pingIntervalMs
                if (!needsHealthCheck || ping(record.id)) {
                    return existing
                }
                appendLog(record.id, "WARN", "常驻进程健康检查失败，准备自动重启")
                evictSlot(record.id, expected = existing)
                val crashes = tracker.recordFailure(clockMs(), crashWindowMs, maxRestartsInWindow, "PING_FAILED")
                publishStatuses()
                if (crashes >= maxRestartsInWindow) {
                    throw ResidentDaemonCircuitOpenException(record.id, crashes)
                }
                delayFn(computeBackoffMs(crashes))
            } else {
                evictSlot(record.id, expected = existing)
            }
        }

        val evictedForCap = mutableListOf<DaemonSlot>()
        poolMutex.withLock {
            slots[record.id]?.takeIf { it.installStamp == stamp && it.session.isAlive }?.let { return it }
            while (slots.size >= maxActiveSlots) {
                val lru = slots.values
                    .filterNot { it.inFlight }
                    .minByOrNull { it.lastActiveAt }
                    ?: throw ResidentDaemonLaunchException(
                        "常驻插件槽位已满（上限 $maxActiveSlots）",
                        "RESIDENT_SLOTS_FULL",
                    )
                if (slots.remove(lru.pluginId, lru)) {
                    evictedForCap += lru
                }
            }
            val spawned = launchNewSlot(record, runtime, stamp, hostBridge, tracker)
            slots[record.id] = spawned
            evictedForCap.forEach { it.dispose() }
            publishStatuses()
            return spawned
        }
    }

    private suspend fun launchNewSlot(
        record: Plugin2Record,
        runtime: Plugin2RuntimeRef,
        stamp: String,
        initialHostBridge: suspend (String, JSONObject) -> JSONObject,
        tracker: RestartTracker,
    ): DaemonSlot {
        val installDir = File(record.installDir).canonicalFile
        val entryFile = record.resolveInstallFile(runtime.entry)
        if (!entryFile.isFile || !entryFile.canRead()) {
            throw Plugin2InvocationDenied("插件运行入口不可用", "PLUGIN2_TOOL_ENTRY_UNAVAILABLE")
        }
        val cacheParent = cacheRootProvider().apply { mkdirs() }
        val stagingRoot = Files.createTempDirectory(cacheParent.toPath(), "p2-resident-").toFile()
        val stagedCodeDir = File(stagingRoot, "code").apply { mkdirs() }
        val dataDir = dataDirProvider(record.id).apply { mkdirs() }
        val isThirdParty = record.trustTier == PluginTrustTier.THIRD_PARTY_IMPORTED
        val requireRootless = if (isThirdParty) true else defaultRootlessForTrusted
        val daemonToken = Plugin2ReverseHostBridge.generateToken()
        val activeBridgeRef = AtomicReference<suspend (String, JSONObject) -> JSONObject>(initialHostBridge)
        val reverseBridge = Plugin2ReverseHostBridge(
            isolatedExport = false,
            hostBridge = { method, params -> activeBridgeRef.get().invoke(method, params) },
            networkUrlValidator = if (isThirdParty) { url -> networkUrlValidator(record, url) } else null,
        )
        try {
            copyPlugin2LinuxCode(installDir, stagedCodeDir)
            val stagedEntry = File(stagedCodeDir, runtime.entry).canonicalFile
            require(stagedEntry.toPath().startsWith(stagedCodeDir.canonicalFile.toPath()) && stagedEntry.isFile) {
                "插件运行入口越界或无效"
            }
            val env = buildMap {
                put("NEXO_PLUGIN_ID", record.id)
                put("NEXO_PLUGIN_VERSION", record.version)
                put("NEXO_PLUGIN_TRUST_TIER", record.trustTier.wireValue)
                put("NEXO_PLUGIN_DATA_DIR", UbuntuPluginSubprocessBackend.GUEST_DATA_MOUNT)
                put("NEXO_PLUGIN_RESIDENT", "1")
                put("NEXO_PLUGIN_DAEMON_TOKEN", daemonToken)
                put("NEXO_PLUGIN_BRIDGE_URL", reverseBridge.url)
                put("NEXO_PLUGIN_BRIDGE_TOKEN", reverseBridge.token)
                if (isThirdParty) {
                    put("NEXO_PLUGIN_NETWORK_RESTRICTED", "1")
                    put("HTTP_PROXY", reverseBridge.proxyUrl)
                    put("HTTPS_PROXY", reverseBridge.proxyUrl)
                    put("ALL_PROXY", reverseBridge.proxyUrl)
                    put("http_proxy", reverseBridge.proxyUrl)
                    put("https_proxy", reverseBridge.proxyUrl)
                    put("all_proxy", reverseBridge.proxyUrl)
                    put("NO_PROXY", "127.0.0.1,localhost")
                    put("no_proxy", "127.0.0.1,localhost")
                    put("NODE_USE_ENV_PROXY", "1")
                }
            }
            val spec = ResidentDaemonLaunchSpec(
                record = record,
                runtime = runtime,
                stagedCodeDir = stagedCodeDir,
                dataDir = dataDir,
                requireRootless = requireRootless,
                isolateFromHostStorage = isThirdParty,
                restrictDirectNetwork = isThirdParty,
                daemonToken = daemonToken,
                bridgeUrl = reverseBridge.url,
                bridgeProxyUrl = reverseBridge.proxyUrl,
                bridgeToken = reverseBridge.token,
                env = env,
            )
            val session = launcherProvider().launch(spec)
            val now = clockMs()
            appendLog(record.id, "INFO", "常驻进程已启动（pid=${session.pid ?: -1}）")
            return DaemonSlot(
                pluginId = record.id,
                installStamp = stamp,
                session = session,
                reverseBridge = reverseBridge,
                stagingRoot = stagingRoot,
                activeBridgeRef = activeBridgeRef,
                lastActiveAt = now,
                lastHealthCheckAt = now,
            )
        } catch (failure: Throwable) {
            runCatching { reverseBridge.close() }
            runCatching { stagingRoot.deleteRecursively() }
            if (failure is CancellationException || failure is Plugin2InvocationDenied || failure is RunSuspendedForApprovalException) throw failure
            val failNow = clockMs()
            val crashes = tracker.recordFailure(failNow, crashWindowMs, maxRestartsInWindow, failure.message)
            publishStatuses(failNow)
            if (crashes >= maxRestartsInWindow) {
                throw ResidentDaemonCircuitOpenException(record.id, crashes)
            }
            if (failure is ResidentDaemonLaunchException) throw failure
            throw ResidentDaemonLaunchException(
                "常驻进程启动失败：${failure.message ?: failure.javaClass.simpleName}",
                "RESIDENT_LAUNCH_FAILED",
                failure,
            )
        }
    }

    private suspend fun evictSlot(pluginId: String, expected: DaemonSlot) {
        val removed = poolMutex.withLock { slots.remove(pluginId, expected) }
        if (removed) expected.dispose()
    }

    private fun installStamp(record: Plugin2Record): String =
        "${record.version}:${record.installDir}:${record.updatedAt}"

    private fun computeBackoffMs(restartOrdinal: Int): Long {
        val shift = (restartOrdinal - 1).coerceIn(0, 10)
        return (baseBackoffMs shl shift).coerceAtMost(maxBackoffMs)
    }

    private fun publishStatuses(nowMs: Long = clockMs()) {
        _statusFlow.value = statusSnapshot(nowMs)
    }

    companion object {
        const val DEFAULT_MAX_ACTIVE_SLOTS: Int = 3
        const val DEFAULT_IDLE_TTL_MS: Long = 15L * 60_000L
        const val DEFAULT_MAX_RESTARTS_IN_WINDOW: Int = 3
        const val DEFAULT_CRASH_WINDOW_MS: Long = 5L * 60_000L
        const val DEFAULT_BASE_BACKOFF_MS: Long = 500L
        const val DEFAULT_MAX_BACKOFF_MS: Long = 8_000L
        const val DEFAULT_PING_INTERVAL_MS: Long = 60_000L
        private const val ACTIVE_WINDOW_MS: Long = 60_000L
    }
}
