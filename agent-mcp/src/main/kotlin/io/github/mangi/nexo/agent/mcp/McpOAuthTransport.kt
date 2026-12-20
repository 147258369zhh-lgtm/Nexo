package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.agent.network.NexoHttpClient
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import io.github.mangi.nexo.agent.network.NexoNetworkProxyProvider
import io.github.mangi.nexo.agent.network.TailscaleTrafficScope
import io.github.mangi.nexo.core.isPublicNetworkAddress
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Challenge
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response

fun interface McpOAuthTransport {
    suspend fun execute(request: Request): McpOAuthResponse
}

internal object McpOAuthProbe
internal object McpOAuthRegistrationRequest

class McpOAuthResponse(val status: Int, val body: String? = null, val challenges: List<Challenge> = emptyList())

/** Dedicated HTTPS client: never use MCP/browser cookies or proxy auth; supports safe same-host/HTTPS redirects and system proxy. */
internal class McpOAuthHttpsTransport : McpOAuthTransport {
    override suspend fun execute(request: Request): McpOAuthResponse {
        var current = request
        repeat(MAX_REDIRECTS + 1) { hop ->
            current.url.requirePublicOAuthHost()
            val outcome = executeOnce(current)
            val location = outcome.redirectLocation
            if (location == null || hop == MAX_REDIRECTS) return outcome.response
            current = buildRedirectRequest(current, outcome.response.status, location) ?: return outcome.response
        }
        throw McpOAuthException(McpOAuthError.NETWORK)
    }

    private data class HopOutcome(val response: McpOAuthResponse, val redirectLocation: String? = null)

    private suspend fun executeOnce(request: Request): HopOutcome = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request.newBuilder().tag(AtomicBoolean::class.java, AtomicBoolean()).build())
        continuation.invokeOnCancellation { call.cancel() }
        try {
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(McpOAuthException(
                        if (e is UnsafeOAuthDestination) McpOAuthError.UNSAFE_DESTINATION else McpOAuthError.NETWORK,
                    )))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use {
                            val redirectLocation = if (it.code in REDIRECT_STATUS_CODES) it.header("Location") else null
                            val mapped = when {
                                request.tag(McpOAuthProbe::class.java) != null -> McpOAuthResponse(it.code, challenges = it.challenges())
                                it.code == 200 || it.code == 400 || (it.code == 201 && request.tag(McpOAuthRegistrationRequest::class.java) != null) -> McpOAuthResponse(it.code, it.boundedJsonBody())
                                else -> McpOAuthResponse(it.code)
                            }
                            HopOutcome(mapped, redirectLocation)
                        }.let { Result.success(it) }
                    } catch (_: Exception) {
                        Result.failure(McpOAuthException(McpOAuthError.NETWORK))
                    }
                    continuation.resumeWith(result)
                }
            })
        } catch (_: Exception) {
            continuation.resumeWith(Result.failure(McpOAuthException(McpOAuthError.NETWORK)))
        }
    }

    private fun buildRedirectRequest(original: Request, status: Int, location: String): Request? {
        val nextUrl = original.url.resolve(location.trim()) ?: return null
        if (!nextUrl.isHttps) return null
        nextUrl.requirePublicOAuthHost()
        val sameHost = nextUrl.host.equals(original.url.host, ignoreCase = true) && nextUrl.port == original.url.port
        val isGetOrHead = original.method.equals("GET", ignoreCase = true) || original.method.equals("HEAD", ignoreCase = true)
        val isProbe = original.tag(McpOAuthProbe::class.java) != null
        // Never redirect credential-bearing POSTs (token exchange / DCR) to a different host.
        if (!isGetOrHead && !isProbe && !sameHost) return null
        val builder = original.newBuilder().url(nextUrl)
        if (!sameHost) {
            builder.removeHeader("Authorization")
            builder.removeHeader("Cookie")
        }
        return when (status) {
            307, 308 -> builder.build()
            301, 302 -> {
                if (isGetOrHead) builder.get().build()
                else if (sameHost) builder.build()
                else null
            }
            else -> null
        }
    }

    private fun Response.boundedJsonBody(): String? {
        val payload = body
        val source = payload.source()
        if (payload.contentLength() > MAX_RESPONSE_BYTES || source.request(MAX_RESPONSE_BYTES + 1)) {
            throw IOException("MCP OAuth response exceeds size limit")
        }
        return source.readUtf8()
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 128L * 1024
        const val MAX_REDIRECTS = 3
        val REDIRECT_STATUS_CODES = setOf(301, 302, 307, 308)
        val client = NexoHttpClient.base.newBuilder()
            .proxySelector(NexoNetworkProxyProvider.proxySelector(TailscaleTrafficScope.CONNECTORS))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .authenticator(Authenticator.NONE)
            .callTimeout(20, TimeUnit.SECONDS)
            .dns(Dns { host ->
                if (host.equals("localhost", true) || host.endsWith(".localhost", true)) throw UnsafeOAuthDestination()
                if (NexoNetworkProxyProvider.shouldBypassLocalDns(host, TailscaleTrafficScope.CONNECTORS)) {
                    return@Dns NexoNetworkProxyProvider.tailnetDeferredAddresses(host)
                }
                Dns.SYSTEM.lookup(host).also { if (it.isEmpty() || it.any { address -> !isPublicOAuthAddress(address) }) throw UnsafeOAuthDestination() }
            })
            .addNetworkInterceptor { chain ->
                // Prevent any HTTP follow-up from replaying an authorization code or rotating refresh token.
                val request = chain.request()
                val route = chain.connection()?.route()
                val address = route?.socketAddress?.address
                val direct = route?.proxy?.type() == Proxy.Type.DIRECT
                val viaTailnetProxy = !direct && NexoNetworkProxyProvider.shouldBypassLocalDns(request.url.host, TailscaleTrafficScope.CONNECTORS)
                if (!request.url.isHttps || address == null || (!viaTailnetProxy && direct && !isPublicOAuthAddress(address))) {
                    throw UnsafeOAuthDestination()
                }
                if (request.tag(AtomicBoolean::class.java)?.compareAndSet(false, true) != true) throw IOException("MCP OAuth request repeated")
                chain.proceed(request)
            }
            .build()
    }
}

fun HttpUrl.requirePublicOAuthHost() {
    val hostname = host.trimEnd('.')
    oauthCheck(isHttps && hostname != "localhost" && !hostname.endsWith(".localhost"), McpOAuthError.UNSAFE_DESTINATION)
    if (NexoNetworkProxyProvider.shouldBypassLocalDns(hostname, TailscaleTrafficScope.CONNECTORS)) return
    // OkHttp bypasses custom DNS for literal addresses; reject them before connecting if nonpublic.
    if (':' in hostname || hostname.all { it in '0'..'9' || it == '.' }) {
        val literal = runCatching { InetAddress.getByName(hostname) }.getOrNull()
        oauthCheck(literal != null && isPublicOAuthAddress(literal), McpOAuthError.UNSAFE_DESTINATION)
    }
}

private class UnsafeOAuthDestination : UnknownHostException("MCP OAuth destination is not public")

/** Check resolved addresses, not a hostname string or a separate unpinned DNS lookup. */
internal fun isPublicOAuthAddress(address: InetAddress): Boolean = isPublicNetworkAddress(address)
