package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.network.NexoNetworkProxyProvider
import io.github.mangi.nexo.agent.network.TailscaleTrafficScope
import java.io.IOException
import okhttp3.ConnectionSpec
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

/** Host adapter delegating pure OkHttp rules to [ModelHttpTransportPolicy] and adding Tailscale cleartext routing. */
internal object ModelHttpTransport {
    fun isLoopbackHttp(url: HttpUrl): Boolean = ModelHttpTransportPolicy.isLoopbackHttp(url)

    fun isTailnetHttp(url: HttpUrl): Boolean = !url.isHttps &&
        url.username.isEmpty() && url.password.isEmpty() &&
        NexoNetworkProxyProvider.shouldAllowTailnetCleartextHttp(url.host, TailscaleTrafficScope.MODELS)

    fun httpsOnly(builder: OkHttpClient.Builder): OkHttpClient.Builder =
        ModelHttpTransportPolicy.httpsOnly(builder)

    fun forEndpoint(client: OkHttpClient, endpoint: String, allowInsecureHttp: Boolean = false): OkHttpClient =
        ModelHttpTransportPolicy.forEndpoint(
            client = client,
            endpoint = endpoint,
            allowInsecureHttp = allowInsecureHttp,
            tailnetCleartextClient = { endpointClient, url ->
                if (isTailnetHttp(url)) tailnetCleartext(endpointClient.newBuilder(), url.host, url.port).build()
                else null
            },
        )

    fun googleFrontendClientForLargeResponse(client: OkHttpClient, endpoint: String): OkHttpClient =
        ModelHttpTransportPolicy.googleFrontendClientForLargeResponse(client, endpoint)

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

    fun loopback(builder: OkHttpClient.Builder, host: String, port: Int): OkHttpClient.Builder =
        ModelHttpTransportPolicy.loopback(builder, host, port)
}
