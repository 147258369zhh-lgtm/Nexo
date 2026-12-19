package io.github.mangi.nexo.fork.a2a

import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelConfig
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelKind
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelState
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelStatus
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelTransport

/**
 * Default loopback-only transport adapter (no VPN slot occupied).
 */
class DirectLoopbackTunnelTransport(
    private val advertisedEndpointProvider: () -> String? = { null },
    private val clock: () -> Long = System::currentTimeMillis,
) : A2ATunnelTransport {
    override val kind: A2ATunnelKind = A2ATunnelKind.NONE

    @Volatile
    private var currentStatus: A2ATunnelStatus = A2ATunnelStatus(
        kind = kind,
        state = A2ATunnelState.STOPPED,
        occupiesAndroidVpnSlot = false,
        detail = "Direct loopback listener stopped",
    )

    override fun status(): A2ATunnelStatus = currentStatus

    override fun start(config: A2ATunnelConfig): A2ATunnelStatus {
        require(config.kind == A2ATunnelKind.NONE) { "DirectLoopbackTunnelTransport requires A2ATunnelKind.NONE" }
        val endpoint = advertisedEndpointProvider()?.takeIf(A2AInboundConfigStore::isValidAdvertisedEndpoint)
        currentStatus = A2ATunnelStatus(
            kind = kind,
            state = A2ATunnelState.CONNECTED,
            advertisedEndpoint = endpoint,
            occupiesAndroidVpnSlot = false,
            detail = if (endpoint != null) "Direct listener via verified endpoint"
            else "Direct listener on ${config.localTargetHost}:${config.localTargetPort}",
            updatedAtMs = clock(),
        )
        return currentStatus
    }

    override fun stop(): A2ATunnelStatus {
        currentStatus = A2ATunnelStatus(
            kind = kind,
            state = A2ATunnelState.STOPPED,
            advertisedEndpoint = null,
            occupiesAndroidVpnSlot = false,
            detail = "Direct loopback listener stopped",
            updatedAtMs = clock(),
        )
        return currentStatus
    }
}

/**
 * Adapter for system-installed Tailscale VPN (occupies Android's VpnService slot).
 */
class SystemTailscaleTunnelTransport(
    private val tailscaleAddressProvider: () -> String? = A2AInboundConfigStore::currentTailscaleAddress,
    private val advertisedEndpointProvider: () -> String? = { null },
    private val clock: () -> Long = System::currentTimeMillis,
) : A2ATunnelTransport {
    override val kind: A2ATunnelKind = A2ATunnelKind.SYSTEM_TAILSCALE

    @Volatile
    private var currentStatus: A2ATunnelStatus = A2ATunnelStatus(
        kind = kind,
        state = A2ATunnelState.STOPPED,
        occupiesAndroidVpnSlot = true,
        detail = "System Tailscale tunnel stopped",
    )

    override fun status(): A2ATunnelStatus = currentStatus

    override fun start(config: A2ATunnelConfig): A2ATunnelStatus {
        require(config.kind == A2ATunnelKind.SYSTEM_TAILSCALE) {
            "SystemTailscaleTunnelTransport requires A2ATunnelKind.SYSTEM_TAILSCALE"
        }
        val tsIp = tailscaleAddressProvider()?.takeIf(String::isNotBlank)
        val endpoint = advertisedEndpointProvider()?.takeIf(A2AInboundConfigStore::isValidAdvertisedEndpoint)
            ?: tsIp?.let { "http://$it:${config.localTargetPort}/a2a".takeIf(A2AInboundConfigStore::isValidAdvertisedEndpoint) }
        currentStatus = if (tsIp != null) {
            A2ATunnelStatus(
                kind = kind,
                state = A2ATunnelState.CONNECTED,
                advertisedEndpoint = endpoint,
                occupiesAndroidVpnSlot = true,
                detail = "System Tailscale interface active ($tsIp -> ${config.localTargetHost}:${config.localTargetPort})",
                updatedAtMs = clock(),
            )
        } else {
            A2ATunnelStatus(
                kind = kind,
                state = A2ATunnelState.UNAVAILABLE,
                advertisedEndpoint = null,
                occupiesAndroidVpnSlot = true,
                detail = "System Tailscale interface not detected (100.64.0.0/10)",
                updatedAtMs = clock(),
            )
        }
        return currentStatus
    }

    override fun stop(): A2ATunnelStatus {
        currentStatus = A2ATunnelStatus(
            kind = kind,
            state = A2ATunnelState.STOPPED,
            advertisedEndpoint = null,
            occupiesAndroidVpnSlot = true,
            detail = "System Tailscale tunnel stopped",
            updatedAtMs = clock(),
        )
        return currentStatus
    }
}

/**
 * Pure-Kotlin placeholder seam for a future userspace Go `tsnet` daemon.
 *
 * Guarantees `occupiesAndroidVpnSlot = false` and never bundles a Go binary; returns [A2ATunnelState.STOPPED]
 * cleanly until an explicit userspace daemon implementation is installed.
 */
class TsnetUserspaceTunnelPlaceholder(
    private val clock: () -> Long = System::currentTimeMillis,
) : A2ATunnelTransport {
    override val kind: A2ATunnelKind = A2ATunnelKind.TSNET_USERSPACE

    override fun status(): A2ATunnelStatus = A2ATunnelStatus(
        kind = kind,
        state = A2ATunnelState.STOPPED,
        advertisedEndpoint = null,
        occupiesAndroidVpnSlot = false,
        detail = DETAIL_PLACEHOLDER,
        updatedAtMs = clock(),
    )

    override fun start(config: A2ATunnelConfig): A2ATunnelStatus {
        require(config.kind == A2ATunnelKind.TSNET_USERSPACE) {
            "TsnetUserspaceTunnelPlaceholder requires A2ATunnelKind.TSNET_USERSPACE"
        }
        return status()
    }

    override fun stop(): A2ATunnelStatus = status()

    companion object {
        const val DETAIL_PLACEHOLDER: String =
            "Userspace tsnet daemon is not bundled; placeholder seam active without occupying Android VPN slot"
    }
}

object A2ATunnelAdapterFactory {
    fun create(
        kind: A2ATunnelKind,
        advertisedEndpointProvider: () -> String? = { null },
        tailscaleAddressProvider: () -> String? = A2AInboundConfigStore::currentTailscaleAddress,
        tsnetBinaryLocator: TsnetBinaryLocator = TsnetBinaryLocator.default(),
        tsnetProcessSpawner: TsnetProcessSpawner = SystemTsnetProcessSpawner,
        tsnetSocks5Port: Int = TsnetUserspaceTunnelTransport.DEFAULT_SOCKS5_PORT,
    ): A2ATunnelTransport = when (kind) {
        A2ATunnelKind.NONE -> DirectLoopbackTunnelTransport(advertisedEndpointProvider)
        A2ATunnelKind.SYSTEM_TAILSCALE -> SystemTailscaleTunnelTransport(
            tailscaleAddressProvider = tailscaleAddressProvider,
            advertisedEndpointProvider = advertisedEndpointProvider,
        )
        A2ATunnelKind.TSNET_USERSPACE -> TsnetUserspaceTunnelTransport(
            binaryLocator = tsnetBinaryLocator,
            processSpawner = tsnetProcessSpawner,
            advertisedEndpointProvider = advertisedEndpointProvider,
            socks5Port = tsnetSocks5Port,
        )
    }
}
