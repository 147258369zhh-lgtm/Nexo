package io.github.mangi.nexo.agent.network

import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

enum class TailscaleTrafficScope {
    MODELS,
    BROWSER,
    CONNECTORS,
    REMOTE_DEV,
    GENERAL,
}

data class TailscaleInboundForwardSpec(
    val name: String,
    val listenPort: Int,
    val localPort: Int,
)

interface TailscaleInboundForwardListener {
    fun onForwardRegistered(spec: TailscaleInboundForwardSpec)
    fun onForwardUnregistered(name: String)
}

/**
 * Global Tailscale network connectivity facade shared across Models, WebView Browser,
 * MCP, REST Connectors, Plugins, A2A, and Remote Dev.
 */
object NexoNetworkProxyProvider {

    @Volatile private var tailscaleActive: Boolean = false
    @Volatile private var exitNodeActive: Boolean = false
    @Volatile private var socksPort: Int = 0
    @Volatile private var httpPort: Int = 0
    @Volatile private var tailnetIp: String? = null
    @Volatile private var magicDnsName: String? = null
    @Volatile private var routeAllTraffic: Boolean = false
    @Volatile private var routeModels: Boolean = true
    @Volatile private var routeBrowser: Boolean = true
    @Volatile private var routeConnectors: Boolean = true
    @Volatile private var routeRemoteDev: Boolean = true

    private val inboundForwards = ConcurrentHashMap<String, TailscaleInboundForwardSpec>()
    private val forwardListeners = CopyOnWriteArrayList<TailscaleInboundForwardListener>()

    fun isTailscaleActive(): Boolean = tailscaleActive

    /**
     * Returns true for Tailscale CGNAT IPv4 (`100.64.0.0/10`), Tailscale ULA IPv6
     * (`fd7a:115c:a1e0::/48`), and MagicDNS hostnames (`*.ts.net`).
     */
    fun isTailnetHost(host: String): Boolean {
        val clean = normalizeHost(host)
        if (clean.isEmpty()) return false
        if (clean.endsWith(".ts.net") && clean.length > ".ts.net".length) return true
        if (isIpv4Literal(clean)) {
            val parts = clean.split('.')
            if (parts.size != 4) return false
            val first = parts[0].toIntOrNull() ?: return false
            val second = parts[1].toIntOrNull() ?: return false
            val third = parts[2].toIntOrNull() ?: return false
            val fourth = parts[3].toIntOrNull() ?: return false
            if (first !in 0..255 || second !in 0..255 || third !in 0..255 || fourth !in 0..255) return false
            return first == 100 && (second and 0xC0) == 64
        }
        if (':' in clean) {
            val address = runCatching { InetAddress.getByName(clean) }.getOrNull() ?: return false
            return isTailnetInetAddress(address)
        }
        return false
    }

    fun socksProxy(): Proxy? {
        val port = socksPort
        if (!tailscaleActive || port !in 1..65535) return null
        return Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("127.0.0.1", port))
    }

    fun httpProxy(): Proxy? {
        val port = httpPort
        if (!tailscaleActive || port !in 1..65535) return null
        return Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("127.0.0.1", port))
    }

    /**
     * Returns a local Tailscale proxy (preferring SOCKS5, falling back to HTTP) when Tailscale is
     * active and either [host] is a tailnet destination or `routeAllTraffic` is enabled.
     * Always returns [Proxy.NO_PROXY] for loopback / miniapp local origins.
     */
    fun proxyForHost(host: String): Proxy = proxyForHost(host, TailscaleTrafficScope.GENERAL)

    fun proxyForHost(host: String, scope: TailscaleTrafficScope): Proxy {
        if (!tailscaleActive || !isScopeEnabled(scope)) return Proxy.NO_PROXY
        val clean = normalizeHost(host)
        if (clean.isEmpty() || isBypassLocalHost(clean)) return Proxy.NO_PROXY
        // Always route tailnet CGNAT/ULA/*.ts.net hosts via tsnet.
        // For routeAllTraffic, only proxy public hosts when an actual Tailscale Exit Node is active
        // (or for RFC1918/ULA private subnet hosts); otherwise let public cloud APIs use Android's
        // direct network / VPN so they never fail with 502 Bad Gateway.
        val shouldRoute = isTailnetHost(clean) ||
            (routeAllTraffic && (exitNodeActive || isPrivateLanHost(clean)))
        if (!shouldRoute) return Proxy.NO_PROXY
        // Prefer HTTP proxy for OkHttp/HttpURLConnection so *.ts.net MagicDNS hostnames
        // are resolved inside tsnet without leaking to Android's local Dns.SYSTEM.
        return httpProxy() ?: socksProxy() ?: Proxy.NO_PROXY
    }

    fun proxySelector(scope: TailscaleTrafficScope = TailscaleTrafficScope.GENERAL): ProxySelector =
        object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> {
                val host = uri?.host?.takeIf(String::isNotBlank) ?: return listOf(Proxy.NO_PROXY)
                val proxy = proxyForHost(host, scope)
                if (proxy == Proxy.NO_PROXY) return listOf(Proxy.NO_PROXY)
                return if (isTailnetHost(host)) listOf(proxy) else listOf(proxy, Proxy.NO_PROXY)
            }

            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
        }

    fun isScopeEnabled(scope: TailscaleTrafficScope): Boolean = when (scope) {
        TailscaleTrafficScope.MODELS -> routeModels
        TailscaleTrafficScope.BROWSER -> routeBrowser
        TailscaleTrafficScope.CONNECTORS -> routeConnectors
        TailscaleTrafficScope.REMOTE_DEV -> routeRemoteDev
        TailscaleTrafficScope.GENERAL -> true
    }

    /**
     * True when local `Dns.SYSTEM` pre-resolution should be bypassed because the destination is a
     * Tailscale host routed through the embedded tsnet proxy (which handles MagicDNS internally).
     */
    fun shouldBypassLocalDns(
        host: String,
        scope: TailscaleTrafficScope = TailscaleTrafficScope.CONNECTORS,
    ): Boolean = tailscaleActive && isScopeEnabled(scope) && isTailnetHost(host) &&
        (socksPort in 1..65535 || httpPort in 1..65535)

    /**
     * Synthetic non-network placeholder for OkHttp custom [okhttp3.Dns] implementations when
     * [shouldBypassLocalDns] is true; actual MagicDNS resolution happens inside the tsnet proxy.
     */
    fun tailnetDeferredAddresses(hostname: String): List<InetAddress> {
        val clean = normalizeHost(hostname)
        if (isIpv4Literal(clean) || ':' in clean) {
            runCatching { InetAddress.getByName(clean) }.getOrNull()?.let { return listOf(it) }
        }
        return listOf(InetAddress.getByAddress(clean, byteArrayOf(100, 64, 0, 1)))
    }

    /**
     * True when cleartext HTTP (e.g. home PC Ollama / vLLM / LM Studio) is permitted because
     * traffic is encrypted end-to-end inside the WireGuard tailnet tunnel.
     */
    fun shouldAllowTailnetCleartextHttp(
        host: String,
        scope: TailscaleTrafficScope = TailscaleTrafficScope.MODELS,
    ): Boolean = tailscaleActive && isScopeEnabled(scope) && isTailnetHost(host)

    fun registerInboundForward(name: String, listenPort: Int, localPort: Int) {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty()) { "Forward name must not be blank" }
        require(listenPort in 1..65535 && localPort in 1..65535) { "Invalid forward port" }
        val spec = TailscaleInboundForwardSpec(cleanName, listenPort, localPort)
        inboundForwards[cleanName] = spec
        forwardListeners.forEach { listener -> runCatching { listener.onForwardRegistered(spec) } }
    }

    fun unregisterInboundForward(name: String) {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return
        inboundForwards.remove(cleanName)
        forwardListeners.forEach { listener -> runCatching { listener.onForwardUnregistered(cleanName) } }
    }

    fun registeredInboundForwards(): List<TailscaleInboundForwardSpec> =
        inboundForwards.values.sortedBy { it.name }

    fun addForwardListener(listener: TailscaleInboundForwardListener) {
        forwardListeners.addIfAbsent(listener)
    }

    fun removeForwardListener(listener: TailscaleInboundForwardListener) {
        forwardListeners.remove(listener)
    }

    fun currentTailnetIp(): String? = tailnetIp

    fun currentMagicDnsName(): String? = magicDnsName

    fun httpProxyPort(): Int = if (tailscaleActive && httpPort in 1..65535) httpPort else 0

    fun updateRuntimeState(
        active: Boolean,
        socksPort: Int,
        httpPort: Int,
        tailnetIp: String?,
        magicDnsName: String?,
        exitNodeActive: Boolean = false,
    ) {
        this.tailscaleActive = active
        this.exitNodeActive = active && exitNodeActive
        this.socksPort = if (active && socksPort in 1..65535) socksPort else 0
        this.httpPort = if (active && httpPort in 1..65535) httpPort else 0
        this.tailnetIp = if (active) tailnetIp?.trim()?.takeIf(String::isNotEmpty) else null
        this.magicDnsName = if (active) magicDnsName?.trim()?.trimEnd('.')?.takeIf(String::isNotEmpty) else null
    }

    fun updateRoutingPolicy(
        routeAllTraffic: Boolean,
        routeModels: Boolean,
        routeBrowser: Boolean,
        routeConnectors: Boolean,
        routeRemoteDev: Boolean,
    ) {
        this.routeAllTraffic = routeAllTraffic
        this.routeModels = routeModels
        this.routeBrowser = routeBrowser
        this.routeConnectors = routeConnectors
        this.routeRemoteDev = routeRemoteDev
    }

    fun resetForTesting() {
        tailscaleActive = false
        exitNodeActive = false
        socksPort = 0
        httpPort = 0
        tailnetIp = null
        magicDnsName = null
        routeAllTraffic = false
        routeModels = true
        routeBrowser = true
        routeConnectors = true
        routeRemoteDev = true
        inboundForwards.clear()
        forwardListeners.clear()
    }

    fun isTailnetInetAddress(address: InetAddress): Boolean = when (address) {
        is Inet4Address -> {
            val b = address.address
            (b[0].toInt() and 0xFF) == 100 && ((b[1].toInt() and 0xFF) and 0xC0) == 64
        }
        is Inet6Address -> {
            val b = address.address
            b.size == 16 &&
                (b[0].toInt() and 0xFF) == 0xFD &&
                (b[1].toInt() and 0xFF) == 0x7A &&
                (b[2].toInt() and 0xFF) == 0x11 &&
                (b[3].toInt() and 0xFF) == 0x5C &&
                (b[4].toInt() and 0xFF) == 0xA1 &&
                (b[5].toInt() and 0xFF) == 0xE0
        }
        else -> false
    }

    fun isPrivateLanHost(normalizedHost: String): Boolean {
        if (!isIpv4Literal(normalizedHost)) return false
        val parts = normalizedHost.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        val c = parts[2].toIntOrNull() ?: return false
        val d = parts[3].toIntOrNull() ?: return false
        if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
    }

    fun isBypassLocalHost(normalizedHost: String): Boolean {
        if (normalizedHost == "localhost" || normalizedHost.endsWith(".localhost")) return true
        if (normalizedHost == "127.0.0.1" || normalizedHost == "::1" || normalizedHost == "0.0.0.0") return true
        if (normalizedHost.endsWith(".miniapp.nexo.local") || normalizedHost == "miniapp.nexo.local") return true
        if (normalizedHost.startsWith("127.")) return true
        return false
    }

    fun normalizeHost(host: String): String =
        host.trim().removePrefix("[").removeSuffix("]").trimEnd('.').lowercase(Locale.ROOT)

    private fun isIpv4Literal(host: String): Boolean =
        host.isNotEmpty() && host.all { it in '0'..'9' || it == '.' }
}
