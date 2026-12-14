package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.network.NexoNetworkProxyProvider
import io.github.mangi.nexo.agent.network.TailscaleTrafficScope
import okhttp3.ConnectionSpec
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException

internal object ModelHttpTransport {
    private val loopbackHosts = setOf("127.0.0.1", "::1", "localhost")
    private val tls = listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS)

    fun isLoopbackHttp(url: HttpUrl): Boolean = !url.isHttps && url.host in loopbackHosts &&
        url.username.isEmpty() && url.password.isEmpty()

    fun isTailnetHttp(url: HttpUrl): Boolean = !url.isHttps &&
        url.username.isEmpty() && url.password.isEmpty() &&
        NexoNetworkProxyProvider.shouldAllowTailnetCleartextHttp(url.host, TailscaleTrafficScope.MODELS)

    fun httpsOnly(builder: OkHttpClient.Builder): OkHttpClient.Builder =
        builder.connectionSpecs(tls).followSslRedirects(false)

    fun forEndpoint(client: OkHttpClient, endpoint: String, allowInsecureHttp: Boolean = false): OkHttpClient {
        val url = endpoint.toHttpUrlOrNull() ?: return client
        if (url.isHttps) return client
        if (allowInsecureHttp) {
            require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
                "HTTP model endpoint must not contain credentials, query, or fragment"
            }
            return configuredCleartext(client.newBuilder(), url).build()
        }
        if (isTailnetHttp(url)) {
            return tailnetCleartext(client.newBuilder(), url.host, url.port).build()
        }
        require(isLoopbackHttp(url)) {
            "非本机模型服务必须使用 HTTPS；如需使用明文 HTTP，请在服务商设置中开启「允许此服务商使用 HTTP」"
        }
        return loopback(client.newBuilder(), url.host, url.port).build()
    }

    private fun configuredCleartext(builder: OkHttpClient.Builder, endpoint: HttpUrl): OkHttpClient.Builder =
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

    fun tailnetCleartext(builder: OkHttpClient.Builder, host: String, port: Int): OkHttpClient.Builder {
        val normalizedHost = NexoNetworkProxyProvider.normalizeHost(host)
        require(NexoNetworkProxyProvider.isTailnetHost(normalizedHost) && port in 1..65535)
        return builder.connectionSpecs(listOf(ConnectionSpec.CLEARTEXT))
            .proxySelector(NexoNetworkProxyProvider.proxySelector(TailscaleTrafficScope.MODELS))
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val url = chain.request().url
                val reqHost = NexoNetworkProxyProvider.normalizeHost(url.host)
                if (!isTailnetHttp(url) || reqHost != normalizedHost || url.port != port) {
                    throw IOException("Outside configured Tailscale endpoint")
                }
                chain.proceed(chain.request())
            }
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
