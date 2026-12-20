package io.github.mangi.nexo.agent.network

import java.net.URI

internal data class ConfiguredRemoteEndpoint(val url: String, val host: String, val port: Int)

internal fun configuredRemoteEndpoints(urls: List<String>): List<ConfiguredRemoteEndpoint> =
    urls.distinct().mapNotNull { url ->
        val uri = runCatching { URI(url) }.getOrNull() ?: return@mapNotNull null
        val scheme = uri.scheme?.lowercase() ?: return@mapNotNull null
        if (scheme != "http" && scheme != "https") return@mapNotNull null
        val host = uri.host?.let(NexoNetworkProxyProvider::normalizeHost) ?: return@mapNotNull null
        val port = if (uri.port == -1) if (scheme == "https") 443 else 80 else uri.port
        if (host.isEmpty() || port !in 1..65535 || uri.userInfo != null) return@mapNotNull null
        ConfiguredRemoteEndpoint(url, host, port)
    }

internal fun matchLanEndpoints(endpoints: List<ConfiguredRemoteEndpoint>, host: String?, port: Int) =
    endpoints.filter { it.host == host?.let(NexoNetworkProxyProvider::normalizeHost) && it.port == port }
        .map { RemoteEndpointCandidate(it.url, RemoteEndpointEvidence.LAN_SERVICE) }.toSet()

internal fun matchTailscalePeers(endpoints: List<ConfiguredRemoteEndpoint>, peers: List<TailscalePeer>) =
    endpoints.filter { endpoint ->
        peers.any { peer ->
            peer.online && (NexoNetworkProxyProvider.normalizeHost(peer.ip) == endpoint.host ||
                NexoNetworkProxyProvider.normalizeHost(peer.name) == endpoint.host)
        }
    }.map { RemoteEndpointCandidate(it.url, RemoteEndpointEvidence.TAILSCALE_PEER) }.toSet()
