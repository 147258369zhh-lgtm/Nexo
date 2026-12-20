package io.github.mangi.nexo.fork.a2a

import io.github.mangi.nexo.agent.network.GoProcessEnvironment
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelConfig
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelKind
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelState
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelStatus
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelTransport
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

enum class TsnetBinaryKind {
    NEXO_TSNET,
    TAILSCALED_USERSPACE,
}

data class TsnetBinarySpec(
    val executable: File,
    val kind: TsnetBinaryKind,
)

/** Locates an installed userspace `nexo-tsnet` or `tailscaled` binary without occupying Android's VPN slot. */
fun interface TsnetBinaryLocator {
    fun locate(config: A2ATunnelConfig): TsnetBinarySpec?

    companion object {
        fun forSearchDirs(dirs: List<File>): TsnetBinaryLocator = TsnetBinaryLocator { config ->
            val roots = buildList {
                config.stateDirectory?.trim()?.takeIf(String::isNotEmpty)?.let {
                    val sd = File(it)
                    add(sd)
                    add(File(sd, "bin"))
                    sd.parentFile?.let { parent -> add(File(parent, "bin")) }
                }
                addAll(dirs)
            }
            for (root in roots) {
                for ((relPath, kind) in CANDIDATE_RELATIVE_PATHS) {
                    val file = File(root, relPath)
                    if (file.isFile && file.canExecute()) {
                        return@TsnetBinaryLocator TsnetBinarySpec(file, kind)
                    }
                }
            }
            null
        }

        fun forAppFilesDir(filesDir: File): TsnetBinaryLocator = forSearchDirs(
            listOf(
                filesDir,
                File(filesDir, "tsnet"),
                File(filesDir, "bin"),
                File(filesDir, "terminal-user/ubuntu/rootfs"),
                File(filesDir, "terminal/ubuntu/rootfs"),
            ),
        )

        fun default(): TsnetBinaryLocator = forSearchDirs(emptyList())

        private val CANDIDATE_RELATIVE_PATHS: List<Pair<String, TsnetBinaryKind>> = listOf(
            "nexo-tsnet" to TsnetBinaryKind.NEXO_TSNET,
            "bin/nexo-tsnet" to TsnetBinaryKind.NEXO_TSNET,
            "usr/local/bin/nexo-tsnet" to TsnetBinaryKind.NEXO_TSNET,
            "usr/bin/nexo-tsnet" to TsnetBinaryKind.NEXO_TSNET,
            "tailscaled" to TsnetBinaryKind.TAILSCALED_USERSPACE,
            "usr/sbin/tailscaled" to TsnetBinaryKind.TAILSCALED_USERSPACE,
            "usr/bin/tailscaled" to TsnetBinaryKind.TAILSCALED_USERSPACE,
        )
    }
}

/** Process handle abstraction for deterministic unit testing and clean OS termination. */
interface TsnetProcessHandle {
    val isAlive: Boolean
    fun outputStream(): InputStream
    fun destroy()
    fun destroyForcibly()
    fun waitFor(timeoutMs: Long): Boolean
    fun exitCodeOrNull(): Int?
}

/** Spawns the userspace `tsnet` / `tailscaled` helper process. */
fun interface TsnetProcessSpawner {
    fun spawn(command: List<String>, workingDir: File?, env: Map<String, String>): TsnetProcessHandle
}

object SystemTsnetProcessSpawner : TsnetProcessSpawner {
    override fun spawn(command: List<String>, workingDir: File?, env: Map<String, String>): TsnetProcessHandle {
        val pb = ProcessBuilder(command).apply {
            workingDir?.takeIf(File::isDirectory)?.let { directory(it) }
            environment().putAll(env)
            GoProcessEnvironment.applyTo(environment())
            redirectErrorStream(true)
        }
        val process = pb.start()
        return object : TsnetProcessHandle {
            override val isAlive: Boolean get() = process.isAlive
            override fun outputStream(): InputStream = process.inputStream
            override fun destroy() = process.destroy()
            override fun destroyForcibly() {
                process.destroyForcibly()
            }
            override fun waitFor(timeoutMs: Long): Boolean = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            override fun exitCodeOrNull(): Int? = if (process.isAlive) null else runCatching { process.exitValue() }.getOrNull()
        }
    }
}

data class TsnetEndpointObservation(
    val advertisedEndpoint: String? = null,
    val magicDnsHost: String? = null,
    val tailscaleIp: String? = null,
    val ready: Boolean = false,
)

/**
 * Real userspace `tsnet` / `tailscaled --tun=userspace-networking` tunnel transport.
 *
 * Strictly guarantees `occupiesAndroidVpnSlot = false` so Clash / system VpnService apps
 * remain completely undisturbed. Locates an installed userspace helper binary, spawns it with
 * loopback SOCKS5/TCP forwarding (`127.0.0.1:<socksPort>`), monitors stdout for MagicDNS /
 * Tailscale IP readiness, and terminates cleanly on [stop].
 */
class TsnetUserspaceTunnelTransport(
    private val binaryLocator: TsnetBinaryLocator = TsnetBinaryLocator.default(),
    private val processSpawner: TsnetProcessSpawner = SystemTsnetProcessSpawner,
    private val advertisedEndpointProvider: () -> String? = { null },
    private val socks5Port: Int = DEFAULT_SOCKS5_PORT,
    private val startupWaitMs: Long = DEFAULT_STARTUP_WAIT_MS,
    private val stopTimeoutMs: Long = DEFAULT_STOP_TIMEOUT_MS,
    private val missingBinaryState: A2ATunnelState = A2ATunnelState.STOPPED,
    private val clock: () -> Long = System::currentTimeMillis,
) : A2ATunnelTransport {
    override val kind: A2ATunnelKind = A2ATunnelKind.TSNET_USERSPACE

    private val lock = Any()
    private val stopping = AtomicBoolean(false)

    @Volatile
    private var activeProcess: TsnetProcessHandle? = null

    @Volatile
    private var lastConfig: A2ATunnelConfig? = null

    @Volatile
    private var lastLogLine: String = ""

    @Volatile
    private var currentStatus: A2ATunnelStatus = A2ATunnelStatus(
        kind = kind,
        state = A2ATunnelState.STOPPED,
        advertisedEndpoint = null,
        occupiesAndroidVpnSlot = false,
        detail = DETAIL_STOPPED,
    )

    override fun status(): A2ATunnelStatus = synchronized(lock) {
        val proc = activeProcess
        if (proc != null && !proc.isAlive &&
            (currentStatus.state == A2ATunnelState.CONNECTED || currentStatus.state == A2ATunnelState.STARTING)
        ) {
            val code = proc.exitCodeOrNull()
            activeProcess = null
            currentStatus = A2ATunnelStatus(
                kind = kind,
                state = A2ATunnelState.ERROR,
                advertisedEndpoint = null,
                occupiesAndroidVpnSlot = false,
                detail = buildExitDetail(code, lastLogLine),
                updatedAtMs = clock(),
            )
        }
        currentStatus
    }

    override fun start(config: A2ATunnelConfig): A2ATunnelStatus {
        require(config.kind == A2ATunnelKind.TSNET_USERSPACE) {
            "TsnetUserspaceTunnelTransport requires A2ATunnelKind.TSNET_USERSPACE"
        }
        require(config.localTargetHost == A2ATunnelConfig.LOOPBACK_HOST) {
            "TsnetUserspaceTunnelTransport localTargetHost must stay loopback"
        }
        stop()

        val binary = synchronized(lock) { binaryLocator.locate(config) }
        if (binary == null) {
            return synchronized(lock) {
                currentStatus = A2ATunnelStatus(
                    kind = kind,
                    state = missingBinaryState,
                    advertisedEndpoint = null,
                    occupiesAndroidVpnSlot = false,
                    detail = INSTALL_GUIDANCE,
                    updatedAtMs = clock(),
                )
                currentStatus
            }
        }

        val stateDir = resolveStateDir(config)
        runCatching { stateDir.mkdirs() }
        val command = buildCommand(binary, config, stateDir, socks5Port)
        val env = buildMap {
            put("TS_STATE_DIR", stateDir.absolutePath)
            put("NEXO_TSNET_TARGET", "${config.localTargetHost}:${config.localTargetPort}")
            put("NEXO_TSNET_SOCKS5", "${A2ATunnelConfig.LOOPBACK_HOST}:$socks5Port")
            config.hostname?.takeIf(String::isNotBlank)?.let { put("TS_HOSTNAME", it) }
        }

        val process = try {
            processSpawner.spawn(command, stateDir, env)
        } catch (error: Exception) {
            return synchronized(lock) {
                currentStatus = A2ATunnelStatus(
                    kind = kind,
                    state = A2ATunnelState.ERROR,
                    advertisedEndpoint = null,
                    occupiesAndroidVpnSlot = false,
                    detail = "Failed to spawn userspace tsnet daemon: ${error.message ?: error.javaClass.simpleName}",
                    updatedAtMs = clock(),
                )
                currentStatus
            }
        }

        val startupLatch = CountDownLatch(1)
        synchronized(lock) {
            stopping.set(false)
            activeProcess = process
            lastConfig = config
            lastLogLine = ""
            currentStatus = A2ATunnelStatus(
                kind = kind,
                state = A2ATunnelState.STARTING,
                advertisedEndpoint = null,
                occupiesAndroidVpnSlot = false,
                detail = "Starting userspace ${binary.executable.name} (socks5 127.0.0.1:$socks5Port -> ${config.localTargetHost}:${config.localTargetPort})",
                updatedAtMs = clock(),
            )
        }

        startOutputMonitor(process, config, startupLatch)
        runCatching { startupLatch.await(startupWaitMs.coerceIn(50L, 10_000L), TimeUnit.MILLISECONDS) }
        return status()
    }

    override fun stop(): A2ATunnelStatus = synchronized(lock) {
        stopping.set(true)
        val proc = activeProcess
        activeProcess = null
        if (proc != null) {
            runCatching { proc.destroy() }
            val exited = runCatching { proc.waitFor(stopTimeoutMs.coerceIn(50L, 5_000L)) }.getOrDefault(false)
            if (!exited && proc.isAlive) {
                runCatching { proc.destroyForcibly() }
            }
        }
        currentStatus = A2ATunnelStatus(
            kind = kind,
            state = A2ATunnelState.STOPPED,
            advertisedEndpoint = null,
            occupiesAndroidVpnSlot = false,
            detail = DETAIL_STOPPED,
            updatedAtMs = clock(),
        )
        currentStatus
    }

    private fun startOutputMonitor(
        process: TsnetProcessHandle,
        config: A2ATunnelConfig,
        startupLatch: CountDownLatch,
    ) {
        thread(name = "nexo-tsnet-monitor", isDaemon = true) {
            try {
                BufferedReader(InputStreamReader(process.outputStream(), Charsets.UTF_8)).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty()) {
                            handleOutputLine(process, config, trimmed, startupLatch)
                        }
                        line = reader.readLine()
                    }
                }
            } catch (_: Exception) {
                // Stream closed during normal shutdown or process exit.
            } finally {
                handleProcessEof(process, startupLatch)
            }
        }
    }

    private fun handleOutputLine(
        process: TsnetProcessHandle,
        config: A2ATunnelConfig,
        line: String,
        startupLatch: CountDownLatch,
    ) {
        synchronized(lock) {
            if (activeProcess !== process || stopping.get()) return
            lastLogLine = line.take(200)
            val obs = parseOutputLine(line)
            val resolvedEndpoint = obs.advertisedEndpoint
                ?: obs.magicDnsHost?.let { "https://$it/a2a" }
                ?: advertisedEndpointProvider()?.takeIf(A2AInboundConfigStore::isValidAdvertisedEndpoint)
                ?: obs.tailscaleIp?.let { "https://$it/a2a" }
            val validEndpoint = resolvedEndpoint?.takeIf(A2AInboundConfigStore::isValidAdvertisedEndpoint)
            if (validEndpoint != null || obs.ready) {
                val hostDesc = obs.magicDnsHost ?: obs.tailscaleIp ?: validEndpoint.orEmpty()
                currentStatus = A2ATunnelStatus(
                    kind = kind,
                    state = A2ATunnelState.CONNECTED,
                    advertisedEndpoint = validEndpoint,
                    occupiesAndroidVpnSlot = false,
                    detail = "Userspace tsnet active ($hostDesc, socks5 127.0.0.1:$socks5Port -> ${config.localTargetHost}:${config.localTargetPort})",
                    updatedAtMs = clock(),
                )
                startupLatch.countDown()
            }
        }
    }

    private fun handleProcessEof(process: TsnetProcessHandle, startupLatch: CountDownLatch) {
        synchronized(lock) {
            if (activeProcess === process && !stopping.get()) {
                val exitCode = runCatching {
                    process.waitFor(200L)
                    process.exitCodeOrNull()
                }.getOrNull()
                if (!process.isAlive) {
                    activeProcess = null
                    currentStatus = A2ATunnelStatus(
                        kind = kind,
                        state = A2ATunnelState.ERROR,
                        advertisedEndpoint = null,
                        occupiesAndroidVpnSlot = false,
                        detail = buildExitDetail(exitCode, lastLogLine),
                        updatedAtMs = clock(),
                    )
                }
            }
        }
        startupLatch.countDown()
    }

    private fun resolveStateDir(config: A2ATunnelConfig): File {
        val raw = config.stateDirectory?.trim().orEmpty()
        return if (raw.isNotEmpty()) File(raw)
        else File(System.getProperty("java.io.tmpdir"), "nexo-tsnet-state")
    }

    private fun buildExitDetail(exitCode: Int?, tail: String): String = buildString {
        append("Userspace tsnet exited")
        if (exitCode != null) append(" (code=$exitCode)")
        if (tail.isNotBlank()) append(": ").append(tail)
    }

    companion object {
        const val DEFAULT_SOCKS5_PORT = 1055
        const val DEFAULT_STARTUP_WAIT_MS = 1_500L
        const val DEFAULT_STOP_TIMEOUT_MS = 1_500L
        const val DETAIL_STOPPED = "Userspace tsnet tunnel stopped"
        const val INSTALL_GUIDANCE =
            "Userspace tsnet binary not installed (no VPN slot occupied). Install `nexo-tsnet` or `tailscaled` inside Ubuntu (/usr/local/bin/nexo-tsnet or /usr/sbin/tailscaled)."

        private val HTTPS_URL_REGEX = Regex("""https://[a-zA-Z0-9._-]+(?::\d{1,5})?(?:/[a-zA-Z0-9._~/-]*)?""")
        private val MAGIC_DNS_REGEX = Regex("""\b([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*\.ts\.net)\b""", RegexOption.IGNORE_CASE)
        private val TAILSCALE_IP_REGEX = Regex("""\b(100\.(?:6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\.(?:25[0-5]|2[0-4]\d|1?\d?\d)\.(?:25[0-5]|2[0-4]\d|1?\d?\d))\b""")
        private val READY_MARKERS = listOf("backendstate: running", "listening", "tsnet ready", "tailscaled: ready", "socks5 server listening")

        fun buildCommand(
            binary: TsnetBinarySpec,
            config: A2ATunnelConfig,
            stateDir: File,
            socks5Port: Int,
        ): List<String> = when (binary.kind) {
            TsnetBinaryKind.NEXO_TSNET -> buildList {
                add(binary.executable.absolutePath)
                add("--tun=userspace-networking")
                add("--socks5-server=${A2ATunnelConfig.LOOPBACK_HOST}:$socks5Port")
                add("--listen-target=${config.localTargetHost}:${config.localTargetPort}")
                add("--statedir=${stateDir.absolutePath}")
                config.hostname?.takeIf(String::isNotBlank)?.let { add("--hostname=$it") }
            }
            TsnetBinaryKind.TAILSCALED_USERSPACE -> listOf(
                binary.executable.absolutePath,
                "--tun=userspace-networking",
                "--socks5-server=${A2ATunnelConfig.LOOPBACK_HOST}:$socks5Port",
                "--statedir=${stateDir.absolutePath}",
                "--socket=${File(stateDir, "tailscaled.sock").absolutePath}",
                "--port=0",
            )
        }

        fun parseOutputLine(line: String): TsnetEndpointObservation {
            val urlMatch = HTTPS_URL_REGEX.find(line)?.value
            val normalizedUrl = urlMatch?.let(::normalizeEndpointCandidate)
            val magicDns = MAGIC_DNS_REGEX.find(line)?.groupValues?.getOrNull(1)?.lowercase()
            val tsIp = TAILSCALE_IP_REGEX.find(line)?.groupValues?.getOrNull(1)
            val lower = line.lowercase()
            val ready = normalizedUrl != null || magicDns != null || tsIp != null || READY_MARKERS.any(lower::contains)
            return TsnetEndpointObservation(
                advertisedEndpoint = normalizedUrl,
                magicDnsHost = magicDns,
                tailscaleIp = tsIp,
                ready = ready,
            )
        }

        private fun normalizeEndpointCandidate(rawUrl: String): String? = runCatching {
            val uri = URI(rawUrl.trimEnd('.', ',', ';', ')'))
            if (uri.scheme != "https" || uri.host.isNullOrBlank()) return null
            val portPart = if (uri.port in 1..65535) ":${uri.port}" else ""
            val candidate = "https://${uri.host}$portPart/a2a"
            candidate.takeIf(A2AInboundConfigStore::isValidAdvertisedEndpoint)
        }.getOrNull()
    }
}
