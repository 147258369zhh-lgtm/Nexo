package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.network.NexoHttpClient
import android.util.Base64
import io.github.mangi.nexo.agent.network.NexoNetworkProxyProvider
import io.github.mangi.nexo.agent.network.TailscaleTrafficScope
import io.github.mangi.nexo.agent.web.WebHttpResponse
import io.github.mangi.nexo.agent.web.WebHttpTransport
import java.net.Proxy
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.json.JSONObject
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

/** Shared transport for declared page resources and explicitly authorized network.fetch calls. */
object Plugin2NetworkTransport {
    const val MAX_REDIRECT_HOPS: Int = 3
    private const val MAX_SUBRESOURCE_BYTES: Int = 2 * 1024 * 1024
    private const val MAX_NETWORK_FETCH_BYTES: Int = 1024 * 1024
    fun isRedirect(status: Int) = status == 301 || status == 302 || status == 303 || status == 307 || status == 308
    private val SENSITIVE_HEADERS = setOf("authorization", "proxy-authorization", "cookie", "x-api-key", "api-key")

    private val strictSubresourceClient: OkHttpClient by lazy {
        buildStrictClient(enforcePublicDns = true)
    }

    private fun buildStrictClient(
        enforcePublicDns: Boolean,
        allowLoopbackDns: Boolean = false,
    ): OkHttpClient {
        val baseProxySelector = NexoNetworkProxyProvider.proxySelector(TailscaleTrafficScope.CONNECTORS)
        val effectiveProxySelector = if (allowLoopbackDns) {
            object : java.net.ProxySelector() {
                override fun select(uri: URI?): MutableList<Proxy> =
                    if (Plugin2RuntimeFenceEnforcer.isLoopbackHost(uri?.host)) {
                        mutableListOf(Proxy.NO_PROXY)
                    } else {
                        baseProxySelector.select(uri)
                    }

                override fun connectFailed(uri: URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) {
                    baseProxySelector.connectFailed(uri, sa, ioe)
                }
            }
        } else {
            baseProxySelector
        }
        return NexoHttpClient.base.newBuilder()
            .proxySelector(effectiveProxySelector)
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .apply {
                if (enforcePublicDns) {
                    dns(object : Dns {
                        override fun lookup(hostname: String) =
                            if (allowLoopbackDns && Plugin2RuntimeFenceEnforcer.isLoopbackHost(hostname)) {
                                Dns.SYSTEM.lookup(hostname)
                            } else if (NexoNetworkProxyProvider.shouldBypassLocalDns(hostname, TailscaleTrafficScope.CONNECTORS)) {
                                NexoNetworkProxyProvider.tailnetDeferredAddresses(hostname)
                            } else {
                                Plugin2ResourceValidation.requirePublicAddresses(Dns.SYSTEM.lookup(hostname))
                            }
                    })
                }
            }
            .build()
    }

    fun getSubresource(url: String, headers: Map<String, String>): WebHttpResponse =
        WebHttpTransport(strictSubresourceClient).use { transport ->
            transport.request(
                rawUrl = url,
                method = "GET",
                headers = headers,
                maxBytes = MAX_SUBRESOURCE_BYTES,
                followRedirects = false,
                includeErrorBody = true,
            )
        }

    suspend fun executeNetworkFetch(
        record: Plugin2Record,
        permissions: MiniAppPermissionStore,
        initialUrl: String,
        initialMethod: String,
        initialHeaders: Map<String, String>,
        initialBody: String?,
        checkCurrent: suspend () -> Unit,
        responseType: String = "text",
        transportOverride: (suspend (url: String, method: String, headers: Map<String, String>, body: ByteArray?, contentType: String?) -> WebHttpResponse)? = null,
    ): JSONObject = withContext(Dispatchers.IO + (RunExecutionScope.current() ?: kotlin.coroutines.EmptyCoroutineContext)) {
        val allowLoopbackDns = Plugin2RuntimeFenceEnforcer.allowsLoopbackForPersonalTrusted(record)
        val enforcePublicDns = record.trustTier.isThirdParty || record.manifest.network.allowedDomains.isNotEmpty()
        val client = if (transportOverride == null) buildStrictClient(enforcePublicDns, allowLoopbackDns) else null
        var currentUrl = initialUrl
        var currentMethod = initialMethod
        var currentBody: ByteArray? = initialBody?.toByteArray(Charsets.UTF_8)
        var currentHeaders = LinkedHashMap(initialHeaders)
        val initialOrigin = originKey(initialUrl)
        val visited = hashSetOf<String>()

        for (hop in 0..MAX_REDIRECT_HOPS) {
            currentCoroutineContext().ensureActive()
            checkCurrent()
            if (hop == 0) Plugin2RuntimeFenceEnforcer.enforceNetworkUrl(record, currentUrl, permissions)
            if (!visited.add("$currentMethod:$currentUrl")) {
                throw Plugin2InvocationDenied("网络请求重定向形成循环", "PLUGIN2_NETWORK_REDIRECT_LOOP")
            }
            val contentType = currentHeaders.entries.firstOrNull { it.key.equals("content-type", ignoreCase = true) }?.value
            val resp = if (transportOverride != null) {
                transportOverride(currentUrl, currentMethod, currentHeaders, currentBody, contentType)
            } else runInterruptible {
                WebHttpTransport(requireNotNull(client)).use { transport ->
                    transport.request(
                        rawUrl = currentUrl,
                        method = currentMethod,
                        headers = currentHeaders,
                        body = currentBody,
                        contentType = contentType,
                        maxBytes = MAX_NETWORK_FETCH_BYTES,
                        followRedirects = false,
                        includeErrorBody = true,
                    )
                }
            }
            currentCoroutineContext().ensureActive()
            checkCurrent()
            if (isRedirect(resp.status)) {
                if (hop >= MAX_REDIRECT_HOPS) {
                    throw Plugin2InvocationDenied("网络请求重定向次数超过上限（$MAX_REDIRECT_HOPS 次）", "PLUGIN2_NETWORK_REDIRECT_LIMIT")
                }
                val location = headerIgnoreCase(resp.headers, "location")
                    ?: throw Plugin2InvocationDenied("重定向响应缺少 Location 目标地址", "PLUGIN2_NETWORK_REDIRECT_INVALID")
                val resolved = currentUrl.toHttpUrlOrNull()?.resolve(location)?.toString()
                    ?: throw Plugin2InvocationDenied("重定向目标地址无效", "PLUGIN2_NETWORK_REDIRECT_INVALID")
                val validated = Plugin2RuntimeFenceEnforcer.enforceNetworkUrl(record, resolved, permissions)
                if (originKey(validated.toString()) != initialOrigin) {
                    currentHeaders = LinkedHashMap(
                        currentHeaders.filterKeys { it.lowercase(Locale.ROOT) !in SENSITIVE_HEADERS },
                    )
                }
                if (resp.status == 303 && currentMethod != "HEAD" ||
                    resp.status in setOf(301, 302) && currentMethod == "POST"
                ) {
                    currentMethod = "GET"
                    currentBody = null
                }
                currentUrl = validated.toString()
                continue
            }
            val out = JSONObject()
                .put("ok", resp.status in 200..299)
                .put("status", resp.status)
                .put("contentType", resp.contentType.orEmpty())
                .put("finalUrl", resp.finalUrl.ifBlank { currentUrl })
                .put("truncated", resp.truncated)
            if (responseType.equals("base64", ignoreCase = true)) {
                out.put("bodyBase64", Base64.encodeToString(resp.bytes, Base64.NO_WRAP))
            } else {
                out.put("body", String(resp.bytes, Charsets.UTF_8))
            }
            return@withContext out
        }
        throw Plugin2InvocationDenied("网络请求重定向次数超过上限（$MAX_REDIRECT_HOPS 次）", "PLUGIN2_NETWORK_REDIRECT_LIMIT")
    }

    fun headerIgnoreCase(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.takeIf(String::isNotBlank)

    private fun originKey(rawUrl: String): String {
        val u = rawUrl.toHttpUrlOrNull() ?: return ""
        return "${u.scheme}://${u.host}:${u.port}"
    }
}
