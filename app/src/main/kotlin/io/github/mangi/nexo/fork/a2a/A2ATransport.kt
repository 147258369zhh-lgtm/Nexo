package io.github.mangi.nexo.fork.a2a

import android.content.Context
import io.github.mangi.nexo.agent.network.NexoNetworkProxyProvider
import io.github.zhh_lgtm.nexo.application.api.HostTransport
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelConfig
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelKind
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelStatus
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelTransport

internal interface A2ATransport : HostTransport {
    override val id: String get() = "a2a"
    suspend fun startSuspend() = start()
    fun tunnelStatus(): A2ATunnelStatus = A2ATunnelStatus(
        kind = A2ATunnelKind.NONE,
        state = io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelState.STOPPED,
        occupiesAndroidVpnSlot = false,
    )
}

private fun inboundTasks(context: Context) = PersistentA2AInboundTaskHandler(
    dao = A2ADatabase.get(context.applicationContext).dao(),
    executor = AgentRuntimeA2AInboundExecutor(context.applicationContext),
)

private class SocketA2ATransport(
    private val engine: A2AInboundEngine,
    private val addressProvider: () -> String?,
    private val tunnel: A2ATunnelTransport,
    private val tunnelConfig: A2ATunnelConfig,
    private val onStarted: () -> Unit = {},
    private val onStopped: () -> Unit = {},
) : A2ATransport {
    override fun start() {
        engine.start()
        tunnel.start(tunnelConfig)
        onStarted()
    }

    override suspend fun startSuspend() {
        engine.startSuspend()
        tunnel.start(tunnelConfig)
        onStarted()
    }

    override fun stop() {
        runCatching { onStopped() }
        runCatching { tunnel.stop() }
        engine.stop()
    }

    override fun currentAddress(): String? =
        (tunnel.status().advertisedEndpoint ?: addressProvider())?.takeIf(::isValidEndpoint)

    override fun tunnelStatus(): A2ATunnelStatus = tunnel.status()
}

internal class LanDirectA2ATransport(
    context: Context,
    snapshot: A2AInboundSnapshot,
    tokenProvider: () -> String,
    externalEndpointProvider: () -> String?,
    accessStore: A2AAccessPolicyStore,
    additionalTokensProvider: () -> List<String> = { emptyList() },
    tunnel: A2ATunnelTransport = A2ATunnelAdapterFactory.create(
        kind = A2ATunnelKind.NONE,
        advertisedEndpointProvider = externalEndpointProvider,
    ),
) : A2ATransport {
    private val fallbackHost: () -> String? = {
        A2AInboundConfigStore.currentLanAddress() ?: A2AInboundConfigStore.currentTailscaleAddress()
    }
    private val delegate = SocketA2ATransport(
        engine = A2AInboundEngine(
            tasks = inboundTasks(context),
            port = snapshot.port,
            bearerTokenProvider = tokenProvider,
            bindAddress = A2ALanBindAddress,
            advertisedEndpointProvider = externalEndpointProvider,
            accessProvider = accessStore::accessFor,
            peerObserver = accessStore::observePeer,
            allowLanClients = true,
            additionalTokensProvider = additionalTokensProvider,
            fallbackHostProvider = fallbackHost,
        ),
        addressProvider = {
            externalEndpointProvider()?.takeIf(::isValidEndpoint)
                ?: autoEndpointForHost(fallbackHost(), snapshot.port)
        },
        tunnel = tunnel,
        tunnelConfig = A2ATunnelConfig(
            kind = tunnel.kind,
            localTargetHost = A2ALanBindAddress,
            localTargetPort = snapshot.port,
        ),
    )
    override fun start() = delegate.start()
    override suspend fun startSuspend() = delegate.startSuspend()
    override fun stop() = delegate.stop()
    override fun currentAddress(): String? = delegate.currentAddress()
    override fun tunnelStatus(): A2ATunnelStatus = delegate.tunnelStatus()
}

internal class TailscaleA2ATransport(
    context: Context,
    snapshot: A2AInboundSnapshot,
    tokenProvider: () -> String,
    externalEndpointProvider: () -> String?,
    accessStore: A2AAccessPolicyStore,
    additionalTokensProvider: () -> List<String> = { emptyList() },
    tunnel: A2ATunnelTransport = A2ATunnelAdapterFactory.create(
        kind = if (snapshot.tunnelKind == A2ATunnelKind.TSNET_USERSPACE) {
            A2ATunnelKind.TSNET_USERSPACE
        } else {
            A2ATunnelKind.SYSTEM_TAILSCALE
        },
        advertisedEndpointProvider = externalEndpointProvider,
    ),
) : A2ATransport {
    private val fallbackHost: () -> String? = {
        A2AInboundConfigStore.currentTailscaleAddress() ?: A2AInboundConfigStore.currentLanAddress()
    }
    private val delegate = SocketA2ATransport(
        engine = A2AInboundEngine(
            tasks = inboundTasks(context),
            port = snapshot.port,
            bearerTokenProvider = tokenProvider,
            bindAddress = A2ABindAddress,
            advertisedEndpointProvider = externalEndpointProvider,
            accessProvider = accessStore::accessFor,
            peerObserver = accessStore::observePeer,
            allowLanClients = false,
            additionalTokensProvider = additionalTokensProvider,
            fallbackHostProvider = fallbackHost,
        ),
        addressProvider = {
            externalEndpointProvider()?.takeIf(::isValidEndpoint)
                ?: autoEndpointForHost(
                    NexoNetworkProxyProvider.currentTailnetIp()
                        ?: NexoNetworkProxyProvider.currentMagicDnsName()
                        ?: A2AInboundConfigStore.currentTailscaleAddress(),
                    snapshot.port,
                )
        },
        tunnel = tunnel,
        tunnelConfig = A2ATunnelConfig(
            kind = tunnel.kind,
            localTargetHost = A2ABindAddress,
            localTargetPort = snapshot.port,
        ),
        onStarted = {
            if (NexoNetworkProxyProvider.isTailscaleActive()) {
                NexoNetworkProxyProvider.registerInboundForward(
                    name = TAILSCALE_FORWARD_NAME,
                    listenPort = snapshot.port,
                    localPort = snapshot.port,
                )
            }
        },
        onStopped = {
            NexoNetworkProxyProvider.unregisterInboundForward(TAILSCALE_FORWARD_NAME)
        },
    )
    override fun start() = delegate.start()
    override suspend fun startSuspend() = delegate.startSuspend()
    override fun stop() = delegate.stop()
    override fun currentAddress(): String? = delegate.currentAddress()
    override fun tunnelStatus(): A2ATunnelStatus = delegate.tunnelStatus()
}

internal object A2ATransportFactory {
    fun create(
        context: Context,
        snapshot: A2AInboundSnapshot,
        tokenProvider: () -> String,
        externalEndpointProvider: () -> String?,
        accessStore: A2AAccessPolicyStore,
        additionalTokensProvider: () -> List<String> = { emptyList() },
    ): A2ATransport = when {
        snapshot.transportMode == A2ATransportMode.TAILSCALE ||
            snapshot.tunnelKind == A2ATunnelKind.SYSTEM_TAILSCALE ||
            snapshot.tunnelKind == A2ATunnelKind.TSNET_USERSPACE ->
            TailscaleA2ATransport(
                context = context,
                snapshot = snapshot,
                tokenProvider = tokenProvider,
                externalEndpointProvider = externalEndpointProvider,
                accessStore = accessStore,
                additionalTokensProvider = additionalTokensProvider,
            )
        else -> LanDirectA2ATransport(
            context = context,
            snapshot = snapshot,
            tokenProvider = tokenProvider,
            externalEndpointProvider = externalEndpointProvider,
            accessStore = accessStore,
            additionalTokensProvider = additionalTokensProvider,
        )
    }
}

private const val TAILSCALE_FORWARD_NAME = "a2a"

private fun autoEndpointForHost(host: String?, port: Int): String? {
    val clean = host?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val formatted = if (clean.contains(':') && !clean.startsWith('[')) "[$clean]" else clean
    return "http://$formatted:$port/a2a".takeIf(::isValidEndpoint)
}

private fun isValidEndpoint(value: String): Boolean = A2AInboundConfigStore.isValidAdvertisedEndpoint(value)
