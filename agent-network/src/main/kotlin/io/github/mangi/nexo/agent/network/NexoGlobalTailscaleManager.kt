package io.github.mangi.nexo.agent.network

import android.content.Context
import android.net.ConnectivityManager
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import io.github.mangi.nexo.agent.browser.AgentBrowserSession
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Proxy
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

enum class TailscaleConnectionState { STOPPED, STARTING, NEEDS_LOGIN, CONNECTED, SYSTEM_FALLBACK, ERROR }

data class TailscalePeer(val name: String, val ip: String, val online: Boolean)

data class TailscaleForwardStatus(
    val name: String,
    val listenPort: Int,
    val localPort: Int,
    val active: Boolean,
    val error: String? = null,
)

data class TailscaleRuntimeSnapshot(
    val state: TailscaleConnectionState = TailscaleConnectionState.STOPPED,
    val loginUrl: String = "",
    val tailnetIp: String? = null,
    val magicDnsName: String? = null,
    val socksPort: Int = 0,
    val httpPort: Int = 0,
    val peers: List<TailscalePeer> = emptyList(),
    val forwards: List<TailscaleForwardStatus> = emptyList(),
    val binaryAvailable: Boolean = false,
    val systemFallbackActive: Boolean = false,
    val exitNodeActive: Boolean = false,
    val lastError: String? = null,
    val updatedAtMs: Long = 0L,
)

/**
 * Global Tailscale daemon supervisor:
 * - Launches SELinux W^X-safe `nativeLibraryDir/libnexo_tsnet_exec.so`
 * - Polls `/status`, pushes inbound forwards (`/forwards`), updates [NexoNetworkProxyProvider] & WebView [ProxyController]
 * - Falls back gracefully to system Tailscale `100.64.0.0/10` interface detection when binary is absent
 */
class NexoGlobalTailscaleManager(
    context: Context,
    val settingsStore: TailscaleSettingsStore = TailscaleSettingsStore(context),
    private val binaryProvider: () -> File = { File(context.applicationContext.applicationInfo.nativeLibraryDir, BINARY_NAME) },
    private val stateDirProvider: () -> File = { File(context.applicationContext.filesDir, "tsnet") },
    private val systemTailnetIpDetector: () -> String? = ::detectSystemTailscaleIpv4,
    private val webViewProxyApplier: (httpPort: Int, enabled: Boolean) -> Unit = { port, enabled ->
        applyWebViewProxyOverride(context.applicationContext, port, enabled)
    },
) {
    private data class DaemonSession(
        val process: Process,
        val controlPort: Int,
        val socksPort: Int,
        val httpPort: Int,
        val authToken: String,
        val usesAuthKey: Boolean,
    )

    private val appContext = context.applicationContext ?: context
    private val lock = Any()
    private val random = SecureRandom()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val proxyExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "nexo-tsnet-control").apply { isDaemon = true } }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val controlHttp by lazy { NexoHttpClient.base.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    }

    @Volatile private var session: DaemonSession? = null
    @Volatile private var pollJob: Job? = null
    @Volatile private var lastAppliedWebViewProxyPort: Int = -1
    @Volatile private var webViewCreated = false
    @Volatile private var httpBridge: LoopbackWakeProxy? = null
    private var socksBridge: LoopbackWakeProxy? = null
    private val idle = DaemonIdleTimeout(lock, TimeUnit.MINUTES.toMillis(15), ::suspendDaemon)
    private val recentStderr = ArrayDeque<String>()

    private val mutableSnapshot = MutableStateFlow(TailscaleRuntimeSnapshot(binaryAvailable = isBinaryExecutable()))
    val snapshot: StateFlow<TailscaleRuntimeSnapshot> = mutableSnapshot.asStateFlow()
    val settings: StateFlow<TailscaleSettings> = settingsStore.settings

    private val forwardListener = object : TailscaleInboundForwardListener {
        override fun onForwardRegistered(spec: TailscaleInboundForwardSpec) {
            proxyExecutor.execute {
                synchronized(lock) {
                    if (session == null && httpBridge != null && settingsStore.current().enabled) startDaemon(false, false)
                }
                pushForwardIfRunning(spec)
            }
        }
        override fun onForwardUnregistered(name: String) {
            proxyExecutor.execute {
                deleteForwardIfRunning(name)
                idle.touch()
            }
        }
    }

    init {
        NexoNetworkProxyProvider.addForwardListener(forwardListener)
        syncRoutingPolicy(settingsStore.current())
        AgentBrowserSession.onBeforeWebViewCreated = { applyCurrentWebViewProxy() }
    }

    fun startIfEnabled() {
        val cfg = settingsStore.current()
        syncRoutingPolicy(cfg)
        if (cfg.enabled) start() else probeSystemFallbackWhenStopped()
    }

    fun start(ignoreAuthKey: Boolean = false): TailscaleRuntimeSnapshot =
        startDaemon(ignoreAuthKey, immediateStatus = true)

    private fun startDaemon(ignoreAuthKey: Boolean, immediateStatus: Boolean): TailscaleRuntimeSnapshot {
        val cfg = settingsStore.current()
        syncRoutingPolicy(cfg)
        if (!cfg.enabled) return stop()
        val binary = binaryProvider()
        if (!binary.isFile || !binary.canExecute()) {
            val sysIp = runCatching { systemTailnetIpDetector() }.getOrNull()
            val snap = if (sysIp != null) {
                TailscaleRuntimeSnapshot(
                    state = TailscaleConnectionState.SYSTEM_FALLBACK, tailnetIp = sysIp,
                    binaryAvailable = false, systemFallbackActive = true, updatedAtMs = System.currentTimeMillis(),
                )
            } else {
                TailscaleRuntimeSnapshot(
                    state = TailscaleConnectionState.ERROR, binaryAvailable = false,
                    lastError = "当前安装包未包含嵌入式 Tailscale 内核（$BINARY_NAME）",
                    updatedAtMs = System.currentTimeMillis(),
                )
            }
            publishSnapshot(snap, cfg)
            return snap
        }

        val launched = synchronized(lock) {
            if (!scope.isActive || !settingsStore.current().enabled) return mutableSnapshot.value
            session?.takeIf { it.process.isAlive && (!ignoreAuthKey || !it.usesAuthKey) }?.let {
                idle.touch()
                return mutableSnapshot.value
            }
            stopLocked(sendShutdown = false)
            launchDaemonLocked(binary, cfg, ignoreAuthKey = ignoreAuthKey)?.also {
                idle.start()
                publishSnapshot(
                    TailscaleRuntimeSnapshot(
                        state = TailscaleConnectionState.STARTING,
                        binaryAvailable = true, updatedAtMs = System.currentTimeMillis(),
                    ),
                    cfg,
                )
                startPollingLoop(launchedByUser = immediateStatus)
            }
        } ?: return mutableSnapshot.value
        if (!immediateStatus) return mutableSnapshot.value
        syncAllForwardsToDaemon(launched)
        return refreshStatus(wake = false)
    }

    fun stop(): TailscaleRuntimeSnapshot = stopInternal(shutdown = true)

    private fun stopInternal(shutdown: Boolean): TailscaleRuntimeSnapshot = synchronized(lock) {
        httpBridge?.close()
        socksBridge?.close()
        httpBridge = null
        socksBridge = null
        stopLocked(sendShutdown = shutdown)
        val cfg = settingsStore.current()
        val snap = TailscaleRuntimeSnapshot(
            state = TailscaleConnectionState.STOPPED,
            binaryAvailable = isBinaryExecutable(),
            updatedAtMs = System.currentTimeMillis(),
        )
        publishSnapshot(snap, cfg)
        return snap
    }

    private fun suspendDaemon() {
        if (NexoNetworkProxyProvider.registeredInboundForwards().isNotEmpty()) {
            idle.start()
            return
        }
        stopLocked(sendShutdown = false)
        // Keep the loopback routing policy intact while the native process is asleep.
        mutableSnapshot.value = TailscaleRuntimeSnapshot(
            state = TailscaleConnectionState.STOPPED,
            binaryAvailable = true, updatedAtMs = System.currentTimeMillis(),
        )
    }

    private suspend fun wakeTarget(socks: Boolean): LoopbackWakeProxy.Target? {
        val owner = synchronized(lock) {
            if (!settingsStore.current().enabled || httpBridge == null) return null
            if (session?.process?.isAlive != true) startDaemon(false, false)
            session ?: return null
        }
        val ready = withTimeoutOrNull(15_000L) {
            snapshot.first { it.state != TailscaleConnectionState.STARTING }
        } ?: return null
        return synchronized(lock) {
            if (session !== owner || ready.state != TailscaleConnectionState.CONNECTED) return null
            LoopbackWakeProxy.Target(if (socks) owner.socksPort else owner.httpPort, idle.acquire())
        }
    }

    fun restart(): TailscaleRuntimeSnapshot { stop(); return start() }

    fun setEnabled(enabled: Boolean): TailscaleRuntimeSnapshot {
        val updated = settingsStore.update { it.copy(enabled = enabled) }
        syncRoutingPolicy(updated)
        return if (enabled) start() else stop()
    }

    /**
     * One-tap browser login helper:
     * forces interactive browser auth mode (bypassing any stale saved AuthKey that prevents
     * tsnet from issuing an AuthURL), triggers `/login`, and refreshes status immediately.
     */
    fun ensureBrowserLogin(): TailscaleRuntimeSnapshot {
        val cfg = settingsStore.current()
        if (!cfg.enabled) {
            val updated = settingsStore.update { it.copy(enabled = true) }
            syncRoutingPolicy(updated)
        }
        val active = session?.takeIf { it.process.isAlive }
        val needsInteractiveRestart = active == null ||
            active.usesAuthKey ||
            mutableSnapshot.value.state == TailscaleConnectionState.ERROR
        if (needsInteractiveRestart) {
            start(ignoreAuthKey = true)
        }
        val ready = session?.takeIf { it.process.isAlive } ?: return mutableSnapshot.value
        val loginJson = controlAttempt { postControlJson(ready, "/login", JSONObject()) }.getOrNull()
        if (loginJson != null) {
            val parsed = parseStatusSnapshot(loginJson, ready)
            if (parsed.loginUrl.isNotBlank() || parsed.state == TailscaleConnectionState.CONNECTED) {
                if (parsed.state == TailscaleConnectionState.CONNECTED) {
                    syncAllForwardsToDaemon(ready)
                    if (!ready.usesAuthKey && settingsStore.current().hasAuthKey) settingsStore.clearAuthKey()
                }
                synchronized(lock) { if (session === ready) publishSnapshot(parsed, settingsStore.current()) }
                return parsed
            }
        }
        return refreshStatus()
    }

    fun updateSettings(transform: (TailscaleSettings) -> TailscaleSettings): TailscaleSettings {
        val previous = settingsStore.current()
        val next = settingsStore.update(transform)
        syncRoutingPolicy(next)
        if (previous.enabled && !next.enabled) stop()
        if (webViewCreated && previous.routeBrowser != next.routeBrowser) syncWebViewProxy(next)
        val currentSession = session?.takeIf { it.process.isAlive }
        if (currentSession != null) {
            if (previous.routeAllTraffic != next.routeAllTraffic) {
                proxyExecutor.execute { controlAttempt { postControlJson(currentSession, "/config", JSONObject().put("routeAll", next.routeAllTraffic)) } }
            }
            if (next.enabled && (previous.hostname != next.hostname || previous.controlUrl != next.controlUrl)) {
                scope.launch { restart() }
            }
        }
        return next
    }

    fun saveAuthKey(rawKey: String) {
        settingsStore.saveAuthKey(rawKey)
        if (settingsStore.current().enabled) scope.launch { restart() }
    }

    fun clearAuthKey() = settingsStore.clearAuthKey()

    fun logout(): TailscaleRuntimeSnapshot {
        if (session == null && settingsStore.current().enabled) start()
        session?.takeIf { it.process.isAlive }?.let { controlAttempt { postControlJson(it, "/logout", JSONObject()) } }
        return refreshStatus()
    }

    fun refreshStatus(): TailscaleRuntimeSnapshot = refreshStatus(wake = true)

    private fun refreshStatus(wake: Boolean): TailscaleRuntimeSnapshot {
        val cfg = settingsStore.current()
        val currentSession = session
        if (currentSession == null || !currentSession.process.isAlive) {
            if (!cfg.enabled) return probeSystemFallbackWhenStopped()
            if (currentSession == null && httpBridge != null) return if (wake) start() else mutableSnapshot.value
            val sysIp = runCatching { systemTailnetIpDetector() }.getOrNull()
            val snap = if (sysIp != null && !isBinaryExecutable()) {
                TailscaleRuntimeSnapshot(
                    state = TailscaleConnectionState.SYSTEM_FALLBACK, tailnetIp = sysIp,
                    binaryAvailable = false, systemFallbackActive = true, updatedAtMs = System.currentTimeMillis(),
                )
            } else {
                mutableSnapshot.value.copy(
                    state = TailscaleConnectionState.STOPPED, binaryAvailable = isBinaryExecutable(),
                    updatedAtMs = System.currentTimeMillis(),
                )
            }
            synchronized(lock) { if (session === currentSession) publishSnapshot(snap, cfg) }
            return snap
        }

        val json = runCatching { getControlJson(currentSession, "/status") }.getOrElse { failure ->
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            val snap = mutableSnapshot.value.copy(
                lastError = failure.message ?: "无法读取 Tailscale 运行状态",
                updatedAtMs = System.currentTimeMillis(),
            )
            synchronized(lock) { if (session === currentSession) publishSnapshot(snap, cfg) }
            return snap
        }

        val parsed = parseStatusSnapshot(json, currentSession)
        if (parsed.state == TailscaleConnectionState.CONNECTED) {
            syncAllForwardsToDaemon(currentSession)
            if (!currentSession.usesAuthKey && cfg.hasAuthKey) {
                settingsStore.clearAuthKey()
            }
        }
        synchronized(lock) { if (session === currentSession) publishSnapshot(parsed, settingsStore.current()) }
        return parsed
    }

    fun applyCurrentWebViewProxy() {
        webViewCreated = true
        syncWebViewProxy(settingsStore.current())
    }

    private fun probeSystemFallbackWhenStopped(): TailscaleRuntimeSnapshot {
        val cfg = settingsStore.current()
        val sysIp = runCatching { systemTailnetIpDetector() }.getOrNull()
        val snap = TailscaleRuntimeSnapshot(
            state = if (sysIp != null) TailscaleConnectionState.SYSTEM_FALLBACK else TailscaleConnectionState.STOPPED,
            tailnetIp = sysIp, binaryAvailable = isBinaryExecutable(),
            systemFallbackActive = sysIp != null, updatedAtMs = System.currentTimeMillis(),
        )
        publishSnapshot(snap, cfg)
        return snap
    }

    private fun startPollingLoop(launchedByUser: Boolean) {
        pollJob?.cancel()
        pollJob = scope.launch {
            if (launchedByUser) delay(FAST_POLL_MS)
            while (isActive) {
                val active = session
                if (active == null || !active.process.isAlive) break
                val snap = refreshStatus(wake = false)
                val intervalMs = when (snap.state) {
                    TailscaleConnectionState.CONNECTED -> CONNECTED_POLL_MS
                    TailscaleConnectionState.STARTING, TailscaleConnectionState.NEEDS_LOGIN -> FAST_POLL_MS
                    else -> SLOW_POLL_MS
                }
                delay(intervalMs)
            }
        }
    }

    private fun launchDaemonLocked(
        binary: File,
        cfg: TailscaleSettings,
        ignoreAuthKey: Boolean = false,
    ): DaemonSession? {
        val stateDir = stateDirProvider().apply { mkdirs() }
        val cacheDir = File(appContext.cacheDir, "tsnet-tmp").apply { mkdirs() }
        val authToken = generateHexToken(32)
        val authKey = if (ignoreAuthKey) null else settingsStore.loadAuthKey()
        val usesAuthKey = !authKey.isNullOrBlank()
        val dnsServers = detectActiveDnsServers(appContext)
        val (ifaceSpec, defaultRouteIf) = detectAndroidInterfaceSnapshot(appContext)

        val command = mutableListOf(
            binary.absolutePath,
            "--state-dir", stateDir.absolutePath,
            "--hostname", cfg.hostname,
            "--control-addr", "127.0.0.1:0",
            "--socks-addr", "127.0.0.1:0",
            "--http-addr", "127.0.0.1:0",
        )
        if (cfg.controlUrl.isNotBlank()) command += listOf("--control-url", cfg.controlUrl)
        if (cfg.routeAllTraffic) command += "--route-all"
        if (usesAuthKey) command += listOf("--authkey-env", ENV_AUTH_KEY)
        if (dnsServers.isNotEmpty()) command += listOf("--dns-servers", dnsServers.joinToString(","))
        if (ifaceSpec.isNotBlank()) command += listOf("--android-interfaces", ifaceSpec)
        if (defaultRouteIf.isNotBlank()) command += listOf("--default-route-if", defaultRouteIf)

        synchronized(recentStderr) { recentStderr.clear() }
        val systemProxyUrl = detectSystemHttpProxyUrl(appContext)
        val envVars = buildDaemonEnvironment(
            stateDirPath = stateDir.absolutePath,
            cacheDirPath = cacheDir.absolutePath,
            authToken = authToken,
            authKey = authKey,
            systemProxyUrl = systemProxyUrl,
        )

        val process = try {
            ProcessBuilder(command)
                .directory(stateDir)
                .apply {
                    environment().apply {
                        clear()
                        putAll(envVars)
                    }
                }
                .start()
        } catch (failure: Exception) {
            AndroidAgentLogger.warn("Failed to spawn embedded tsnet daemon: ${failure.message}")
            publishLaunchFailure("无法启动 Tailscale 进程：${failure.message ?: "启动失败"}", cfg)
            return null
        }

        startStderrCollector(process)

        val handshakeTask = FutureTask { BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).readLine() }
        Thread(handshakeTask, "nexo-tsnet-handshake").apply { isDaemon = true }.start()
        val rawLine = try {
            handshakeTask.get(HANDSHAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (failure: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            throw failure
        } catch (_: TimeoutException) {
            process.destroyForcibly()
            val detail = latestStderrSummary()
            publishLaunchFailure(
                if (detail.isNotBlank()) "Tailscale 节点启动超时：$detail" else "Tailscale 守护进程握手超时",
                cfg,
            )
            return null
        } catch (failure: ExecutionException) {
            process.destroyForcibly()
            val detail = latestStderrSummary()
            publishLaunchFailure(
                "Tailscale 守护进程提前退出：${detail.ifBlank { failure.cause?.message ?: "未知错误" }}",
                cfg,
            )
            return null
        } finally {
            handshakeTask.cancel(true)
        }

        val handshake = runCatching { JSONObject(rawLine.orEmpty()) }.getOrNull()
        val controlPort = handshake?.optInt("controlPort", 0) ?: 0
        val socksPort = handshake?.optInt("socksPort", 0) ?: 0
        val httpPort = handshake?.optInt("httpPort", 0) ?: 0
        if (handshake?.optBoolean("ready", false) != true || controlPort !in 1..65535) {
            process.destroyForcibly()
            val detail = latestStderrSummary()
            publishLaunchFailure(
                if (detail.isNotBlank()) "Tailscale 节点启动失败：$detail" else "Tailscale 守护进程握手响应无效",
                cfg,
            )
            return null
        }
        return DaemonSession(process, controlPort, socksPort, httpPort, authToken, usesAuthKey).also { session = it }
    }

    private fun startStderrCollector(process: Process) {
        Thread({
            runCatching {
                BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).useLines { lines ->
                    lines.forEach { raw ->
                        val trimmed = raw.trim()
                        if (trimmed.isNotEmpty()) {
                            synchronized(recentStderr) {
                                if (recentStderr.size >= 12) recentStderr.removeFirst()
                                recentStderr.addLast(trimmed)
                            }
                        }
                    }
                }
            }
        }, "nexo-tsnet-stderr").apply { isDaemon = true }.start()
    }

    private fun latestStderrSummary(): String = synchronized(recentStderr) {
        recentStderr.lastOrNull()?.take(180).orEmpty()
    }

    private fun publishLaunchFailure(message: String, cfg: TailscaleSettings) = publishSnapshot(
        TailscaleRuntimeSnapshot(
            state = TailscaleConnectionState.ERROR, binaryAvailable = isBinaryExecutable(),
            lastError = message, updatedAtMs = System.currentTimeMillis(),
        ),
        cfg,
    )

    private fun stopLocked(sendShutdown: Boolean) {
        idle.stop()
        pollJob?.cancel()
        pollJob = null
        val old = session
        session = null
        if (old != null) {
            if (sendShutdown && old.process.isAlive) controlAttempt { postControlJson(old, "/shutdown", JSONObject()) }
            runCatching { old.process.outputStream.close() }
            runCatching { old.process.waitFor(400, TimeUnit.MILLISECONDS) }
            if (old.process.isAlive) old.process.destroyForcibly()
        }
    }

    private fun publishSnapshot(snap: TailscaleRuntimeSnapshot, cfg: TailscaleSettings) {
        if (snap.state == TailscaleConnectionState.CONNECTED && cfg.enabled && session != null) {
            if (httpBridge == null) httpBridge = LoopbackWakeProxy(scope) { wakeTarget(false) }
            if (socksBridge == null) socksBridge = LoopbackWakeProxy(scope) { wakeTarget(true) }
        }
        val proxyActive = cfg.enabled && httpBridge != null
        val httpPort = httpBridge?.port ?: 0
        val socksPort = socksBridge?.port ?: 0
        mutableSnapshot.value = snap.copy(httpPort = httpPort, socksPort = socksPort)
        NexoNetworkProxyProvider.updateRuntimeState(
            active = proxyActive || snap.state == TailscaleConnectionState.SYSTEM_FALLBACK,
            socksPort = socksPort,
            httpPort = httpPort,
            tailnetIp = snap.tailnetIp,
            magicDnsName = snap.magicDnsName,
            exitNodeActive = proxyActive && snap.exitNodeActive,
        )
        if (webViewCreated) syncWebViewProxy(cfg)
    }

    private fun syncRoutingPolicy(cfg: TailscaleSettings) = NexoNetworkProxyProvider.updateRoutingPolicy(
        cfg.routeAllTraffic, cfg.routeModels, cfg.routeBrowser, cfg.routeConnectors, cfg.routeRemoteDev,
    )

    private fun syncWebViewProxy(cfg: TailscaleSettings) {
        val desiredPort = if (cfg.enabled && cfg.routeBrowser) httpBridge?.port ?: 0 else 0
        if (desiredPort == lastAppliedWebViewProxyPort) return
        lastAppliedWebViewProxyPort = desiredPort
        runCatching { webViewProxyApplier(desiredPort, desiredPort > 0) }
    }

    private inline fun <T> controlAttempt(block: () -> T): Result<T> = runCatching(block).onFailure {
        if (it is kotlinx.coroutines.CancellationException || it is InterruptedException || it is Error) throw it
        AndroidAgentLogger.warn("Tailscale control failed: ${it.javaClass.simpleName}")
    }

    private fun syncAllForwardsToDaemon(active: DaemonSession) {
        NexoNetworkProxyProvider.registeredInboundForwards().forEach { spec ->
            controlAttempt {
                postControlJson(
                    active, "/forwards",
                    JSONObject().put("name", spec.name).put("listenPort", spec.listenPort).put("localPort", spec.localPort),
                )
            }
        }
    }

    private fun pushForwardIfRunning(spec: TailscaleInboundForwardSpec) {
        val active = session?.takeIf { it.process.isAlive } ?: return
        controlAttempt {
            postControlJson(
                active, "/forwards",
                JSONObject().put("name", spec.name).put("listenPort", spec.listenPort).put("localPort", spec.localPort),
            )
        }
    }

    private fun deleteForwardIfRunning(name: String) {
        val active = session?.takeIf { it.process.isAlive } ?: return
        controlAttempt {
            val encoded = URLEncoder.encode(name, "UTF-8")
            val req = Request.Builder()
                .url("http://127.0.0.1:${active.controlPort}/forwards?name=$encoded")
                .header("Authorization", "Bearer ${active.authToken}")
                .delete()
                .build()
            controlHttp.newCall(req).execute().use { }
        }
    }

    private fun getControlJson(active: DaemonSession, path: String): JSONObject = executeControl(
        Request.Builder()
            .url("http://127.0.0.1:${active.controlPort}$path")
            .header("Authorization", "Bearer ${active.authToken}")
            .header("Accept", "application/json")
            .get()
            .build(),
    )

    private fun postControlJson(active: DaemonSession, path: String, payload: JSONObject): JSONObject = executeControl(
        Request.Builder()
            .url("http://127.0.0.1:${active.controlPort}$path")
            .header("Authorization", "Bearer ${active.authToken}")
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build(),
    )

    private fun executeControl(request: Request): JSONObject = controlHttp.newCall(request).execute().use { resp ->
        val raw = resp.body?.string().orEmpty()
        val json = runCatching { JSONObject(raw) }.getOrNull()
        if (!resp.isSuccessful) {
            throw IllegalStateException(json?.optString("error")?.takeIf(String::isNotBlank) ?: "HTTP ${resp.code}")
        }
        json ?: JSONObject()
    }

    private fun parseStatusSnapshot(json: JSONObject, active: DaemonSession): TailscaleRuntimeSnapshot {
        val state = when (json.optString("state")) {
            "connected" -> TailscaleConnectionState.CONNECTED
            "needs_login" -> TailscaleConnectionState.NEEDS_LOGIN
            "stopped" -> TailscaleConnectionState.STOPPED
            else -> TailscaleConnectionState.STARTING
        }
        val peersArr = json.optJSONArray("peers") ?: JSONArray()
        val peers = (0 until peersArr.length()).mapNotNull { peersArr.optJSONObject(it) }.map { row ->
            TailscalePeer(row.optString("name"), row.optString("ip"), row.optBoolean("online", false))
        }
        val fwdsArr = json.optJSONArray("forwards") ?: JSONArray()
        val forwards = (0 until fwdsArr.length()).mapNotNull { fwdsArr.optJSONObject(it) }.map { row ->
            TailscaleForwardStatus(
                name = row.optString("name"), listenPort = row.optInt("listenPort", 0),
                localPort = row.optInt("localPort", 0), active = row.optBoolean("active", false),
                error = row.optString("error").takeIf(String::isNotBlank),
            )
        }
        return TailscaleRuntimeSnapshot(
            state = state, loginUrl = json.optString("loginUrl"),
            tailnetIp = json.optString("tailnetIp").takeIf(String::isNotBlank),
            magicDnsName = json.optString("magicDnsName").takeIf(String::isNotBlank),
            socksPort = json.optInt("socksPort", active.socksPort),
            httpPort = json.optInt("httpPort", active.httpPort),
            peers = peers, forwards = forwards, binaryAvailable = true, systemFallbackActive = false,
            exitNodeActive = json.optBoolean("exitNodeActive", false),
            lastError = json.optString("error").takeIf(String::isNotBlank),
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    private fun isBinaryExecutable(): Boolean = runCatching { binaryProvider().let { it.isFile && it.canExecute() } }.getOrDefault(false)

    private fun generateHexToken(byteCount: Int): String {
        val digits = "0123456789abcdef"
        val bytes = ByteArray(byteCount).also(random::nextBytes)
        return buildString(byteCount * 2) {
            for (b in bytes) { append(digits[(b.toInt() ushr 4) and 15]); append(digits[b.toInt() and 15]) }
        }
    }

    companion object {
        const val BINARY_NAME = "libnexo_tsnet_exec.so"
        private const val ENV_AUTH_TOKEN = "NEXO_TSNET_AUTH_TOKEN"
        private const val ENV_AUTH_KEY = "NEXO_TSNET_AUTHKEY"
        private const val HANDSHAKE_TIMEOUT_MS = 10_000L
        private const val FAST_POLL_MS = 2_000L
        private const val CONNECTED_POLL_MS = 8_000L
        private const val SLOW_POLL_MS = 5_000L

        @Volatile private var instance: NexoGlobalTailscaleManager? = null

        fun stopIfInitialized() = synchronized(this) {
            instance?.let { manager ->
                instance = null
                NexoNetworkProxyProvider.removeForwardListener(manager.forwardListener)
                manager.proxyExecutor.shutdownNow()
                manager.scope.cancel()
                manager.stopInternal(shutdown = false)
            }
        }

        fun get(context: Context): NexoGlobalTailscaleManager = instance ?: synchronized(this) {
            instance ?: NexoGlobalTailscaleManager(context.applicationContext ?: context).also { instance = it }
        }

        fun initialize(context: Context): NexoGlobalTailscaleManager = get(context).also { manager -> manager.controlAttempt { manager.startIfEnabled() } }

        fun initializeAsync(context: Context): NexoGlobalTailscaleManager = get(context).also { mgr ->
            mgr.scope.launch { runCatching { mgr.startIfEnabled() } }
        }

        fun detectSystemTailscaleIpv4(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().asSequence()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList().asSequence() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { NexoNetworkProxyProvider.isTailnetInetAddress(it) }
                ?.hostAddress
        }.getOrNull()

        fun detectActiveDnsServers(context: Context): List<String> = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching emptyList()
            val lp = cm.getLinkProperties(cm.activeNetwork ?: return@runCatching emptyList()) ?: return@runCatching emptyList()
            val ordered = lp.dnsServers
                .filter { !it.isLinkLocalAddress && !it.isLoopbackAddress }
                .sortedBy { if (it is Inet4Address) 0 else 1 }
                .mapNotNull { it.hostAddress?.trim() }
            filterUsableDnsServers(ordered)
        }.getOrDefault(emptyList())

        fun filterUsableDnsServers(rawServers: List<String>): List<String> {
            val ipv4 = mutableListOf<String>()
            val ipv6 = mutableListOf<String>()
            for (raw in rawServers) {
                val host = raw.trim()
                if (host.isEmpty() || host.contains('%')) continue
                if (host.startsWith("fe80:", ignoreCase = true) || host.startsWith("127.") || host == "::1") continue
                if (host.contains(':')) ipv6 += host else ipv4 += host
            }
            return (ipv4 + ipv6).distinct().take(4)
        }

        fun detectSystemHttpProxyUrl(context: Context): String? = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching null
            val info = cm.defaultProxy ?: cm.getLinkProperties(cm.activeNetwork)?.httpProxy ?: return@runCatching null
            val host = info.host?.trim().orEmpty()
            val port = info.port
            if (host.isNotEmpty() && port in 1..65535) "http://$host:$port" else null
        }.getOrNull()

        fun detectAndroidInterfaceSnapshot(context: Context): Pair<String, String> = runCatching {
            val entries = linkedMapOf<String, MutableList<String>>()
            var defaultIf = ""
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val lp = cm?.getLinkProperties(cm.activeNetwork)
            if (lp != null) {
                val ifName = lp.interfaceName?.trim().orEmpty()
                if (ifName.isNotEmpty()) {
                    defaultIf = ifName
                    val cidrs = lp.linkAddresses.mapNotNull { la ->
                        val addr = la.address?.hostAddress?.substringBefore('%')?.trim()?.takeIf(String::isNotEmpty)
                            ?: return@mapNotNull null
                        "$addr/${la.prefixLength}"
                    }
                    if (cidrs.isNotEmpty()) {
                        entries.getOrPut(ifName) { mutableListOf() }.addAll(cidrs)
                    }
                }
            }
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().forEach { ni ->
                if (!ni.isUp) return@forEach
                val name = ni.name?.trim().orEmpty()
                if (name.isEmpty()) return@forEach
                val cidrs = ni.interfaceAddresses.mapNotNull { ia ->
                    val addr = ia.address?.hostAddress?.substringBefore('%')?.trim()?.takeIf(String::isNotEmpty)
                        ?: return@mapNotNull null
                    val prefix = ia.networkPrefixLength.toInt().takeIf { it > 0 } ?: if (ia.address is Inet4Address) 32 else 128
                    "$addr/$prefix"
                }
                if (cidrs.isNotEmpty()) {
                    val bucket = entries.getOrPut(name) { mutableListOf() }
                    cidrs.forEach { if (it !in bucket) bucket += it }
                    if (defaultIf.isEmpty() && !ni.isLoopback) defaultIf = name
                }
            }
            val spec = entries.entries.joinToString(";") { (name, addrs) -> "$name=${addrs.joinToString(",")}" }
            spec to defaultIf
        }.getOrDefault("" to "")

        fun buildDaemonEnvironment(
            stateDirPath: String,
            cacheDirPath: String,
            authToken: String,
            authKey: String?,
            systemProxyUrl: String?,
        ): Map<String, String> = linkedMapOf<String, String>().apply {
            GoProcessEnvironment.applyTo(this)
            put("HOME", stateDirPath)
            put("XDG_CONFIG_HOME", stateDirPath)
            put("XDG_CACHE_HOME", cacheDirPath)
            put("TMPDIR", cacheDirPath)
            put("ANDROID_ROOT", System.getenv("ANDROID_ROOT")?.takeIf(String::isNotBlank) ?: "/system")
            put("ANDROID_DATA", System.getenv("ANDROID_DATA")?.takeIf(String::isNotBlank) ?: "/data")
            // Android 14+ stores updated system CAs in Conscrypt APEX; expose both dirs to Go crypto/x509.
            put("SSL_CERT_DIR", "/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts")
            put("NO_PROXY", "127.0.0.1,localhost,::1")
            put("no_proxy", "127.0.0.1,localhost,::1")
            if (!systemProxyUrl.isNullOrBlank()) {
                put("HTTP_PROXY", systemProxyUrl)
                put("HTTPS_PROXY", systemProxyUrl)
                put("http_proxy", systemProxyUrl)
                put("https_proxy", systemProxyUrl)
            }
            put(ENV_AUTH_TOKEN, authToken)
            if (!authKey.isNullOrBlank()) put(ENV_AUTH_KEY, authKey)
        }

        fun applyWebViewProxyOverride(context: Context, httpPort: Int, enabled: Boolean) {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return
            val controller = ProxyController.getInstance()
            val executor = context.mainExecutor
            if (enabled && httpPort in 1..65535) {
                val config = ProxyConfig.Builder()
                    .addProxyRule("http://127.0.0.1:$httpPort")
                    .addBypassRule("127.0.0.1")
                    .addBypassRule("localhost")
                    .addBypassRule("<local>")
                    .addBypassRule("*.miniapp.nexo.local")
                    .build()
                controller.setProxyOverride(config, executor) {}
            } else {
                controller.clearProxyOverride(executor) {}
            }
        }
    }
}
