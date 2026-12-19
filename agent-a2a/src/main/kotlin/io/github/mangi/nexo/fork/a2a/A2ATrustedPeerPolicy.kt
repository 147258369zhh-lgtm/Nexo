package io.github.mangi.nexo.fork.a2a

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Identity supplied by the tsnet adapter after it has authenticated a tunnel peer.
 * Reachability inside a Tailnet is not sufficient: the node id and exact endpoint host must both
 * match a user-approved pairing record.
 */
data class A2APairedTunnelPeer(
    val nodeId: String,
    val endpointHost: String,
    val bearerSecretAlias: String?,
    val enabled: Boolean = true,
) {
    init {
        require(nodeId.isNotBlank()) { "A2A peer node id must not be blank" }
        require(endpointHost.isNotBlank()) { "A2A peer endpoint host must not be blank" }
        bearerSecretAlias?.let { alias -> A2ASecretStore.requireValidAlias(alias) }
    }
}

/**
 * Builds the normal SSRF policy from a paired node. A 100.64.0.0/10 address is never trusted merely
 * because it is in the CGNAT range; it must exactly match the host persisted for this node.
 */
object A2ATrustedPeerPolicy {
    fun forEndpoint(
        rawUrl: String,
        peer: A2APairedTunnelPeer,
        authenticatedNodeId: String,
    ): A2APeerPolicy {
        if (!peer.enabled) throw A2AProtocolException("A2A tunnel peer is disabled")
        if (authenticatedNodeId != peer.nodeId) {
            throw A2AProtocolException("A2A tunnel peer identity does not match the pairing record")
        }
        val url = rawUrl.toHttpUrlOrNull() ?: throw A2AProtocolException("Invalid A2A URL")
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw A2AProtocolException("Credentials must not be embedded in A2A URLs")
        }
        if (!url.host.equals(peer.endpointHost.trimEnd('.'), ignoreCase = true)) {
            throw A2AProtocolException("A2A tunnel endpoint does not match the paired peer host")
        }
        if (url.scheme != "https") throw A2AProtocolException("A2A tunnel endpoints require HTTPS")
        return a2aPeerPolicyForManualEndpoint(rawUrl).also { it.validateA2AUrl(rawUrl) }
    }
}
