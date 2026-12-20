package io.github.mangi.nexo.agent.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.io.Closeable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

enum class RemoteEndpointEvidence { LAN_SERVICE, TAILSCALE_PEER }

data class RemoteEndpointCandidate(val url: String, val evidence: RemoteEndpointEvidence)

data class DiscoveredRemotePeer(val name: String, val host: String, val port: Int?, val scheme: String?, val evidence: RemoteEndpointEvidence)

internal fun discoveredTailscalePeers(peers: List<TailscalePeer>): List<DiscoveredRemotePeer> =
    peers.filter { it.online && it.ip.isNotBlank() }
        .map { DiscoveredRemotePeer(it.name, it.ip, null, null, RemoteEndpointEvidence.TAILSCALE_PEER) }

internal fun shouldStartTailscaleDiscovery(enabled: Boolean, scopeEnabled: Boolean, discoverPeers: Boolean, hasTailnetEndpoint: Boolean): Boolean =
    enabled && scopeEnabled && (discoverPeers || hasTailnetEndpoint)

internal fun discoveredLanPeer(name: String, type: String, host: String?, port: Int): DiscoveredRemotePeer? {
    if (host == null || port !in 1..65535 || !NexoNetworkProxyProvider.isPrivateLanHost(host)) return null
    val scheme = if (type.startsWith("_https.")) "https" else "http"
    return DiscoveredRemotePeer(name, host, port, scheme, RemoteEndpointEvidence.LAN_SERVICE)
}

data class RemoteEndpointDiscoveryUpdate(
    val candidates: List<RemoteEndpointCandidate>,
    val errors: List<String> = emptyList(),
    val peers: List<DiscoveredRemotePeer> = emptyList(),
)

/** Reports network discovery evidence without connecting to or authorizing endpoints. */
class RemoteEndpointDiscovery(context: Context, private val tailscale: NexoGlobalTailscaleManager) {
    private val nsd = (context.applicationContext ?: context).getSystemService(Context.NSD_SERVICE) as NsdManager

    /** Close the returned session when discovery is no longer needed. Callbacks may run on any thread. */
    fun discover(
        owner: CoroutineScope,
        configuredUrls: List<String>,
        scope: TailscaleTrafficScope,
        onUpdate: (RemoteEndpointDiscoveryUpdate) -> Unit,
    ): Closeable = Session(owner, nsd, tailscale, configuredUrls, scope, onUpdate).also { it.start() }

    /** Discovers network services and tailnet nodes without connecting or granting access. */
    fun discoverPeers(
        owner: CoroutineScope,
        enableLan: Boolean = true,
        onUpdate: (RemoteEndpointDiscoveryUpdate) -> Unit,
    ): Closeable = Session(owner, nsd, tailscale, emptyList(), TailscaleTrafficScope.CONNECTORS, onUpdate, true, enableLan).also { it.start() }

    private class Session(
        private val owner: CoroutineScope,
        private val nsd: NsdManager,
        private val tailscale: NexoGlobalTailscaleManager,
        urls: List<String>,
        private val trafficScope: TailscaleTrafficScope,
        private val onUpdate: (RemoteEndpointDiscoveryUpdate) -> Unit,
        private val discoverPeers: Boolean = false,
        private val enableLan: Boolean = true,
    ) : Closeable {
        private data class ServiceKey(val name: String, val type: String)

        private val endpoints = configuredRemoteEndpoints(urls)
        private val lock = Any()
        private var monitor: Job? = null
        private val listeners = mutableListOf<NsdManager.DiscoveryListener>()
        private val pending = ArrayDeque<NsdServiceInfo>()
        private val present = mutableSetOf<ServiceKey>()
        private val lan = mutableMapOf<ServiceKey, Set<RemoteEndpointCandidate>>()
        private var peers = emptySet<RemoteEndpointCandidate>()
        private val discoveredLan = mutableMapOf<ServiceKey, DiscoveredRemotePeer>()
        private var discoveredTailscale = emptyList<DiscoveredRemotePeer>()
        private val errors = mutableSetOf<String>()
        private var resolving = false
        private var closed = false

        fun start() {
            publish()
            if (endpoints.isEmpty() && !discoverPeers) return
            monitor = owner.launch(Dispatchers.IO) {
                try {
                    observeTailscale()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    recordError("Tailscale: ${error.javaClass.simpleName}")
                }
            }
            if (!enableLan || (!discoverPeers && endpoints.none { NexoNetworkProxyProvider.isPrivateLanHost(it.host) })) return
            listOf("_https._tcp.", "_http._tcp.").forEach { type ->
                val listener = discoveryListener()
                synchronized(lock) { listeners.add(listener) }
                try {
                    nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
                } catch (error: RuntimeException) {
                    recordError("NSD $type: ${error.message ?: error.javaClass.simpleName}")
                }
            }
        }

        private suspend fun observeTailscale() {
            val settings = tailscale.settingsStore.current()
            val scopeEnabled = when (trafficScope) {
                TailscaleTrafficScope.MODELS -> settings.routeModels
                TailscaleTrafficScope.BROWSER -> settings.routeBrowser
                TailscaleTrafficScope.CONNECTORS -> settings.routeConnectors
                TailscaleTrafficScope.REMOTE_DEV -> settings.routeRemoteDev
                TailscaleTrafficScope.GENERAL -> true
            }
            if (shouldStartTailscaleDiscovery(settings.enabled, scopeEnabled, discoverPeers, endpoints.any { NexoNetworkProxyProvider.isTailnetHost(it.host) })) {
                tailscale.startIfEnabled()
            }
            tailscale.snapshot.collect { snapshot ->
                synchronized(lock) {
                    if (closed) return@collect
                    peers = matchTailscalePeers(endpoints, snapshot.peers)
                    if (discoverPeers) discoveredTailscale = discoveredTailscalePeers(snapshot.peers)
                }
                publish()
            }
        }

        private fun discoveryListener() = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = recordError("NSD $serviceType: $errorCode")
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = recordError("NSD stop $serviceType: $errorCode")
            override fun onServiceFound(service: NsdServiceInfo) {
                synchronized(lock) {
                    if (closed) return
                    if (present.size >= 64 || pending.size >= 64 || !present.add(service.key())) return
                    pending.addLast(service)
                    resolveNextLocked()
                }
            }
            override fun onServiceLost(service: NsdServiceInfo) {
                synchronized(lock) {
                    present.remove(service.key())
                    lan.remove(service.key())
                    discoveredLan.remove(service.key())
                }
                publish()
            }
        }

        @Suppress("DEPRECATION")
        private fun resolveNextLocked() {
            if (closed || resolving || pending.isEmpty()) return
            while (pending.isNotEmpty() && pending.first().key() !in present) pending.removeFirst()
            if (pending.isEmpty()) return
            val service = pending.removeFirst()
            resolving = true
            try {
                nsd.resolveService(service, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        synchronized(lock) {
                            resolving = false
                            if (!closed && errors.size < 16) errors.add("NSD resolve: $errorCode")
                            resolveNextLocked()
                        }
                        publish()
                    }
                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        synchronized(lock) {
                            resolving = false
                            if (!closed && service.key() in present) {
                                lan[service.key()] = matchLanEndpoints(endpoints, serviceInfo.host?.hostAddress, serviceInfo.port)
                                if (discoverPeers) {
                                    discoveredLanPeer(service.serviceName, service.serviceType, serviceInfo.host?.hostAddress, serviceInfo.port)
                                        ?.let { discoveredLan[service.key()] = it }
                                }
                            }
                            resolveNextLocked()
                        }
                        publish()
                    }
                })
            } catch (error: RuntimeException) {
                resolving = false
                if (errors.size < 16) errors.add("NSD resolve: ${error.javaClass.simpleName}")
                resolveNextLocked()
            }
        }

        private fun NsdServiceInfo.key() = ServiceKey(serviceName, serviceType)

        private fun recordError(error: String) {
            synchronized(lock) { if (!closed && errors.size < 16) errors.add(error) }
            publish()
        }

        private fun publish() {
            val update = synchronized(lock) {
                if (closed) return
                RemoteEndpointDiscoveryUpdate((lan.values.flatten() + peers).distinct(), errors.toList(), (discoveredLan.values + discoveredTailscale).distinct())
            }
            onUpdate(update)
        }

        override fun close() {
            val active = synchronized(lock) {
                if (closed) return
                closed = true
                listeners.toList()
            }
            monitor?.cancel()
            active.forEach { listener ->
                try {
                    nsd.stopServiceDiscovery(listener)
                } catch (_: IllegalArgumentException) {
                    // Discovery may already have failed or stopped.
                }
            }
        }
    }
}
