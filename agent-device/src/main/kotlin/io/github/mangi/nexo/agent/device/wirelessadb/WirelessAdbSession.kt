package io.github.mangi.nexo.agent.device.wirelessadb

import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime.ConnectionResult

/** The serial command queue captures this session before waiting for the command lock. */
class WirelessAdbSession(private val connectionChanged: () -> Unit = {}) {
    @Volatile var isRevoked = false
        private set
    @Volatile var client: WirelessAdbWireClient? = null
        private set

    private var cancelTransport: (() -> Unit)? = null

    @Synchronized
    fun trackTransport(cancel: () -> Unit): Boolean {
        if (isRevoked) return false
        cancelTransport = cancel
        return true
    }

    @Synchronized
    fun publish(connectedClient: WirelessAdbWireClient): Boolean {
        if (isRevoked) return false
        client = connectedClient
        connectionChanged()
        return true
    }

    fun ensureConnection(verifyExisting: Boolean, reconnect: () -> ConnectionResult): ConnectionResult {
        if (isRevoked) return ConnectionResult.Revoked
        client?.takeIf { it.isOpen }?.let {
            if (!verifyExisting) return ConnectionResult.Connected
            val verified = verifyShell(it)
            if (verified != ConnectionResult.ConnectionFailed) return verified
        }
        closeConnection()
        return if (isRevoked) ConnectionResult.Revoked else reconnect()
    }

    private fun verifyShell(connectedClient: WirelessAdbWireClient): ConnectionResult {
        // This probe verifies the transport before the requested device action is dispatched.
        val reply = connectedClient.probe { !isRevoked }
        return when {
            isRevoked -> ConnectionResult.Revoked
            reply.ok && reply.outputText().trim() == "NEXO_WIRELESS_ADB" -> ConnectionResult.Connected
            else -> ConnectionResult.ConnectionFailed
        }
    }

    fun verifyAndPublish(connectedClient: WirelessAdbWireClient): ConnectionResult {
        val verified = verifyShell(connectedClient)
        if (verified == ConnectionResult.Connected && publish(connectedClient)) return verified
        connectedClient.close()
        closeConnection()
        return if (isRevoked) ConnectionResult.Revoked else verified
    }

    @Synchronized
    fun releaseTransport(cancel: () -> Unit) {
        if (cancelTransport === cancel) cancelTransport = null
    }

    fun closeConnection() {
        val (cancel, connected) = synchronized(this) { detachConnection() }
        cancel?.invoke()
        connected?.close()
        if (connected != null) connectionChanged()
    }

    fun revoke() {
        val (cancel, connected) = synchronized(this) {
            isRevoked = true
            detachConnection()
        }
        // Close only the raw socket (or wake discovery) from the revocation path.
        if (cancel != null) cancel() else connected?.close()
        if (connected != null) connectionChanged()
    }

    private fun detachConnection(): Pair<(() -> Unit)?, WirelessAdbWireClient?> {
        val connection = cancelTransport to client
        cancelTransport = null
        client = null
        return connection
    }
}
