package io.github.mangi.nexo.agent.model

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import okhttp3.ConnectionSpec
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol

/**
 * Pure OkHttp transport policy for model endpoints:
 * - HTTPS-only enforcement with explicit opt-in cleartext pinning
 * - Google Frontend HTTP/1.1 workaround for OkHttp padded DATA frame flow-control stalls
 * - Loopback cleartext with strict NO_PROXY + DNS + host/port pinning
 */
object ModelHttpTransportPolicy {
    private val loopbackHosts = setOf("127.0.0.1", "::1", "localhost")
    private val tls = listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS)

    fun isLoopbackHttp(url: HttpUrl): Boolean = !url.isHttps && url.host in loopbackHosts &&
        url.username.isEmpty() && url.password.isEmpty()

    fun httpsOnly(builder: OkHttpClient.Builder): OkHttpClient.Builder =
        builder.connectionSpecs(tls).followSslRedirects(false)

    fun forEndpoint(
        client: OkHttpClient,
        endpoint: String,
        allowInsecureHttp: Boolean = false,
        tailnetCleartextClient: ((OkHttpClient, HttpUrl) -> OkHttpClient?)? = null,
    ): OkHttpClient {
        val url = endpoint.toHttpUrlOrNull() ?: return client
        val endpointClient = googleFrontendClientForLargeResponse(client, url)
        if (url.isHttps) return endpointClient
        if (allowInsecureHttp) {
            require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
                "HTTP model endpoint must not contain credentials, query, or fragment"
            }
            return configuredCleartext(endpointClient.newBuilder(), url).build()
        }
        tailnetCleartextClient?.invoke(endpointClient, url)?.let { return it }
        require(isLoopbackHttp(url)) {
            "非本机模型服务必须使用 HTTPS；如需使用明文 HTTP，请在服务商设置中开启「允许此服务商使用 HTTP」"
        }
        return loopback(endpointClient.newBuilder(), url.host, url.port).build()
    }

    /**
     * OkHttp's currently released version does not count HTTP/2 DATA-frame padding towards its
     * inbound connection window. Google Frontend pads frames, so responses on a reused model or
     * media-download connection can stall after the 16 MiB flow-control window. Keep other hosts
     * on their configured protocol list. Remove this workaround after the upstream fix ships.
     */
    fun googleFrontendClientForLargeResponse(client: OkHttpClient, endpoint: String): OkHttpClient {
        val url = endpoint.toHttpUrlOrNull() ?: return client
        return googleFrontendClientForLargeResponse(client, url)
    }

    private fun googleFrontendClientForLargeResponse(client: OkHttpClient, url: HttpUrl): OkHttpClient {
        if (!url.isHttps || (url.host != "googleapis.com" && !url.host.endsWith(".googleapis.com"))) return client
        return client.newBuilder().protocols(listOf(Protocol.HTTP_1_1)).build()
    }

    fun configuredCleartext(builder: OkHttpClient.Builder, endpoint: HttpUrl): OkHttpClient.Builder =
        builder.connectionSpecs(listOf(ConnectionSpec.CLEARTEXT))
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val requestUrl = chain.request().url
                if (requestUrl.isHttps || requestUrl.username.isNotEmpty() || requestUrl.password.isNotEmpty() ||
                    requestUrl.host != endpoint.host || requestUrl.port != endpoint.port
                ) {
                    throw IOException("Outside explicitly allowed HTTP model endpoint")
                }
                chain.proceed(chain.request())
            }

    fun loopback(builder: OkHttpClient.Builder, host: String, port: Int): OkHttpClient.Builder {
        require(host in loopbackHosts && port in 1..65535)
        return builder.connectionSpecs(listOf(ConnectionSpec.CLEARTEXT))
            .proxy(Proxy.NO_PROXY)
            .dns { requested ->
                if (requested != host) throw UnknownHostException("Outside configured loopback host")
                when (host) {
                    "::1" -> listOf(InetAddress.getByAddress(ByteArray(16).apply { this[15] = 1 }))
                    else -> listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                }
            }
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val url = chain.request().url
                if (!isLoopbackHttp(url) || url.host != host || url.port != port) {
                    throw IOException("Outside configured loopback endpoint")
                }
                chain.proceed(chain.request())
            }
    }
}
