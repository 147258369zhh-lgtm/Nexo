package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.device.LocalNetworkPermission
import io.github.mangi.nexo.agent.network.NexoGlobalTailscaleManager
import io.github.mangi.nexo.agent.network.NexoNetworkProxyProvider
import io.github.mangi.nexo.agent.network.RemoteEndpointDiscovery
import io.github.mangi.nexo.agent.network.TailscaleTrafficScope
import java.net.URI
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Advisory presence only. Never adds a binding or changes authorization. */
internal object RunPeerPresence {
    data class Status(val candidates: Int, val discoveryErrors: Int)
    private val active = MutableStateFlow<Map<String, Status>>(emptyMap())
    val byRun = active.asStateFlow()

    fun open(context: Context, runId: String, urls: List<String>): AutoCloseable? {
        if (urls.isEmpty() || LocalNetworkPermission.accessState(context) == LocalNetworkPermission.AccessState.DENIED) return null
        val eligible = urls.filter { url ->
            val uri = runCatching { URI(url) }.getOrNull() ?: return@filter false
            val host = uri.host?.let(NexoNetworkProxyProvider::normalizeHost) ?: return@filter false
            uri.userInfo == null && uri.query == null && uri.fragment == null &&
                (NexoNetworkProxyProvider.isPrivateLanHost(host) || NexoNetworkProxyProvider.isTailnetHost(host))
        }.take(64)
        if (eligible.isEmpty()) return null
        val discovery = RemoteEndpointDiscovery(context, NexoGlobalTailscaleManager.get(context))
        val lock = Any()
        var closed = false
        val session = discovery.discover(io.github.mangi.nexo.NexoApp.scopeFor(context), eligible, TailscaleTrafficScope.CONNECTORS) { update ->
            synchronized(lock) {
                if (!closed) active.update { it + (runId to Status(update.candidates.map { c -> c.url }.distinct().size, update.errors.size)) }
            }
        }
        return AutoCloseable {
            synchronized(lock) {
                closed = true
                active.update { it - runId }
            }
            session.close()
        }
    }
}
