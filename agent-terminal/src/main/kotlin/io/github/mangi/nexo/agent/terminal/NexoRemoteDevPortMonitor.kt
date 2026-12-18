package io.github.mangi.nexo.agent.terminal

import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Descriptor for a monitored loopback development port. */
data class RemoteDevPortSpec(
    val port: Int,
    val label: String,
    val scheme: String = "http",
    val managed: Boolean = false,
) {
    init {
        require(port in 1..65535) { "Invalid port: $port" }
    }
}

/** Live TCP probe result for a local development port. */
data class RemoteDevPortStatus(
    val port: Int,
    val label: String,
    val alive: Boolean,
    val url: String,
    val scheme: String = "http",
    val managed: Boolean = false,
    val lanReachable: Boolean = false,
)

/**
 * Probes active loopback dev ports (`8022` SSH, `8088` WebDAV, common dev server ports
 * `3000`/`5173`/`8000`/`8080`/`8888`, and user-registered / daemon ports) via fast
 * TCP socket connect (<= 200ms timeout per probe).
 */
class NexoRemoteDevPortMonitor(
    private val probeTimeoutMs: Int = DEFAULT_PROBE_TIMEOUT_MS,
    private val tcpProbe: (host: String, port: Int, timeoutMs: Int) -> Boolean = ::defaultTcpProbe,
    private val defaultSpecs: List<RemoteDevPortSpec> = DEFAULT_PORT_SPECS,
) {
    private val customPorts = ConcurrentHashMap<Int, RemoteDevPortSpec>()
    private val effectiveTimeoutMs: Int = probeTimeoutMs.coerceIn(MIN_PROBE_TIMEOUT_MS, MAX_PROBE_TIMEOUT_MS)

    fun registerPort(port: Int, label: String, scheme: String = "http"): RemoteDevPortSpec {
        val cleanLabel = label.trim().ifEmpty { "Port $port" }.take(24)
        val cleanScheme = scheme.trim().lowercase().ifEmpty { "http" }
        val spec = RemoteDevPortSpec(port = port, label = cleanLabel, scheme = cleanScheme, managed = false)
        customPorts[port] = spec
        return spec
    }

    fun unregisterPort(port: Int): Boolean = customPorts.remove(port) != null

    fun registeredPorts(): List<RemoteDevPortSpec> = customPorts.values.sortedBy { it.port }

    /**
     * Probes all default, user-registered, and [extraPorts] on `127.0.0.1` in parallel.
     * Returned URLs use [displayHost] (e.g. phone LAN IP or `127.0.0.1`).
     */
    fun probeAll(
        displayHost: String = LOOPBACK_HOST,
        extraPorts: List<RemoteDevPortSpec> = emptyList(),
        activeOnly: Boolean = false,
    ): List<RemoteDevPortStatus> {
        val merged = LinkedHashMap<Int, RemoteDevPortSpec>()
        defaultSpecs.forEach { merged[it.port] = it }
        customPorts.values.sortedBy { it.port }.forEach { merged[it.port] = it }
        extraPorts.forEach { spec ->
            if (spec.port !in merged) merged[spec.port] = spec
        }
        val specs = merged.values.toList()
        if (specs.isEmpty()) return emptyList()

        val safeHost = displayHost.trim().ifEmpty { LOOPBACK_HOST }
        val results = probeBatch(specs, safeHost)
        return if (activeOnly) results.filter { it.alive } else results
    }

    private fun probeBatch(specs: List<RemoteDevPortSpec>, displayHost: String): List<RemoteDevPortStatus> {
        if (specs.size == 1) {
            return listOf(probeSingle(specs.first(), displayHost))
        }
        val poolSize = specs.size.coerceAtMost(MAX_PROBE_THREADS)
        val executor = Executors.newFixedThreadPool(poolSize) { r ->
            Thread(r, "nexo-port-probe").apply { isDaemon = true }
        }
        return try {
            val tasks = specs.map { spec ->
                Callable { probeSingle(spec, displayHost) }
            }
            val futures = executor.invokeAll(tasks, (effectiveTimeoutMs.toLong() * 3L).coerceAtLeast(450L), TimeUnit.MILLISECONDS)
            specs.mapIndexed { idx, spec ->
                val future = futures.getOrNull(idx)
                val status = if (future != null && future.isDone && !future.isCancelled) {
                    runCatching { future.get() }.getOrNull()
                } else null
                status ?: RemoteDevPortStatus(
                    port = spec.port,
                    label = spec.label,
                    alive = false,
                    url = formatUrl(spec, LOOPBACK_HOST),
                    scheme = spec.scheme,
                    managed = spec.managed,
                    lanReachable = false,
                )
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun probeSingle(spec: RemoteDevPortSpec, displayHost: String): RemoteDevPortStatus {
        val ipv4Alive = runCatching { tcpProbe(LOOPBACK_HOST, spec.port, effectiveTimeoutMs) }.getOrDefault(false)
        val ipv6Alive = if (ipv4Alive) false else {
            runCatching { tcpProbe(LOOPBACK_HOST_V6, spec.port, effectiveTimeoutMs) }.getOrDefault(false)
        }
        val loopbackAlive = ipv4Alive || ipv6Alive
        val normalizedDisplay = displayHost.trim().removePrefix("[").removeSuffix("]")
        val hasDistinctLanHost = normalizedDisplay != LOOPBACK_HOST &&
            normalizedDisplay != LOOPBACK_HOST_V6 &&
            !normalizedDisplay.equals("localhost", ignoreCase = true)
        val lanAlive = if (hasDistinctLanHost) {
            runCatching { tcpProbe(displayHost, spec.port, effectiveTimeoutMs) }.getOrDefault(false)
        } else {
            false
        }
        val alive = loopbackAlive || lanAlive
        val effectiveHost = when {
            lanAlive -> displayHost
            ipv6Alive && !ipv4Alive -> "[$LOOPBACK_HOST_V6]"
            else -> LOOPBACK_HOST
        }
        return RemoteDevPortStatus(
            port = spec.port,
            label = spec.label,
            alive = alive,
            url = formatUrl(spec, effectiveHost),
            scheme = spec.scheme,
            managed = spec.managed,
            lanReachable = lanAlive,
        )
    }

    companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
        const val LOOPBACK_HOST_V6 = "::1"
        const val DEFAULT_PROBE_TIMEOUT_MS = 150
        const val MIN_PROBE_TIMEOUT_MS = 20
        const val MAX_PROBE_TIMEOUT_MS = 200
        private const val MAX_PROBE_THREADS = 6

        val DEFAULT_PORT_SPECS: List<RemoteDevPortSpec> = listOf(
            RemoteDevPortSpec(port = 8022, label = "SSH", scheme = "ssh", managed = true),
            RemoteDevPortSpec(port = 8088, label = "WebDAV", scheme = "http", managed = true),
            RemoteDevPortSpec(port = 3000, label = "Dev 3000", scheme = "http"),
            RemoteDevPortSpec(port = 5173, label = "Vite", scheme = "http"),
            RemoteDevPortSpec(port = 8000, label = "HTTP 8000", scheme = "http"),
            RemoteDevPortSpec(port = 8080, label = "HTTP 8080", scheme = "http"),
            RemoteDevPortSpec(port = 8888, label = "Jupyter", scheme = "http"),
        )

        private val DAEMON_PORT_PATTERNS = listOf(
            Regex("""(?:--port|-p)\s*[=\s]\s*(\d{2,5})\b"""),
            Regex("""(?:127\.0\.0\.1|0\.0\.0\.0|localhost|\[::1\]|\[::\]):(\d{2,5})\b"""),
            Regex("""http\.server\s+(\d{2,5})\b"""),
        )

        fun defaultTcpProbe(host: String, port: Int, timeoutMs: Int): Boolean {
            val clamped = timeoutMs.coerceIn(MIN_PROBE_TIMEOUT_MS, MAX_PROBE_TIMEOUT_MS)
            return runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), clamped)
                    true
                }
            }.getOrDefault(false)
        }

        fun formatUrl(spec: RemoteDevPortSpec, host: String): String = when (spec.scheme.lowercase()) {
            "ssh" -> "ssh://$host:${spec.port}"
            else -> "${spec.scheme}://$host:${spec.port}"
        }

        /** Extracts probable listening ports from active [DetachedTaskStatus] daemon command lines. */
        fun extractPortsFromDaemons(daemons: List<DetachedTaskStatus>): List<RemoteDevPortSpec> {
            val found = LinkedHashMap<Int, RemoteDevPortSpec>()
            daemons.filter { it.running }.forEach { status ->
                val cmd = status.task.command
                val label = status.task.description.trim().ifEmpty { "Daemon" }.take(14)
                DAEMON_PORT_PATTERNS.forEach { regex ->
                    regex.findAll(cmd).forEach { match ->
                        val port = match.groupValues.getOrNull(1)?.toIntOrNull() ?: return@forEach
                        if (port in 1024..65535 && port !in found) {
                            found[port] = RemoteDevPortSpec(port = port, label = "$label $port".take(16))
                        }
                    }
                }
            }
            return found.values.toList()
        }
    }
}
