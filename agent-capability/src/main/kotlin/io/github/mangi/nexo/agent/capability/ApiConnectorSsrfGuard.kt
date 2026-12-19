package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.agent.network.NexoNetworkProxyProvider
import io.github.mangi.nexo.agent.network.TailscaleTrafficScope
import io.github.mangi.nexo.core.isPublicNetworkAddress
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.net.UnknownHostException
import java.util.Locale
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

/**
 * Fail-closed SSRF guard for OpenAPI specification fetches, REST API connector executions,
 * and OAuth 2.0 endpoints.
 *
 * Blocks non-HTTP(S) schemes, loopback (`127.0.0.0/8`, `::1`, `localhost`), RFC1918 private
 * networks (`10/8`, `172.16/12`, `192.168/16`), link-local and cloud metadata
 * (`169.254.0.0/16`, `fe80::/10`), unspecified (`0.0.0.0`, `::`), CGNAT (`100.64/10`),
 * unique-local (`fc00::/7`), resolved DNS IPs, connected socket addresses, and redirect targets.
 */
object ApiConnectorSsrfGuard {
    const val CODE_SSRF_BLOCKED = "SSRF_BLOCKED"

    fun validateUrl(
        raw: String,
        requireHttps: Boolean = true,
        allowPrivateEndpoints: Boolean = false,
        errorCode: String = CODE_SSRF_BLOCKED,
    ): HttpUrl {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH ||
            trimmed.any { it.isISOControl() || it.isWhitespace() }
        ) {
            throw ApiConnectorException(errorCode, "目标地址格式无效")
        }
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: throw ApiConnectorException(errorCode, "目标地址格式无效")
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") {
            throw ApiConnectorException(errorCode, "不允许非 HTTP(S) 协议的目标地址")
        }
        val url = trimmed.toHttpUrlOrNull()
            ?: throw ApiConnectorException(errorCode, "目标地址格式无效")
        if (uri.rawUserInfo != null || uri.rawFragment != null) {
            throw ApiConnectorException(errorCode, "目标地址不能包含凭据或片段")
        }
        if (requireHttps && !allowPrivateEndpoints && !url.isHttps) {
            throw ApiConnectorException(errorCode, "目标地址必须使用 HTTPS")
        }
        if (!allowPrivateEndpoints) {
            requirePublicHost(url, errorCode)
        }
        return url
    }

    fun requirePublicHost(url: HttpUrl, errorCode: String = CODE_SSRF_BLOCKED) {
        val normalized = normalizeHost(url.host)
        if (normalized.isEmpty() || isForbiddenLocalHostname(normalized)) {
            throw ApiConnectorException(errorCode, "已阻止访问本机或内网地址")
        }
        if (NexoNetworkProxyProvider.shouldBypassLocalDns(normalized, TailscaleTrafficScope.CONNECTORS)) {
            return
        }
        if (isIpLiteral(normalized)) {
            val address = runCatching { InetAddress.getByName(normalized) }.getOrNull()
            if (address == null || !isPublicNetworkAddress(address)) {
                throw ApiConnectorException(errorCode, "已阻止访问本机、私网或云元数据地址")
            }
        }
    }

    fun validateRedirectTarget(
        currentUrl: HttpUrl,
        locationHeader: String?,
        requireHttps: Boolean = true,
        allowPrivateEndpoints: Boolean = false,
        errorCode: String = CODE_SSRF_BLOCKED,
    ) {
        val location = locationHeader?.trim().orEmpty()
        if (location.isEmpty()) return
        val resolved = currentUrl.resolve(location)
            ?: throw ApiConnectorException(errorCode, "重定向目标协议不受支持，已阻止")
        validateUrl(
            raw = resolved.toString(),
            requireHttps = requireHttps,
            allowPrivateEndpoints = allowPrivateEndpoints,
            errorCode = errorCode,
        )
    }

    fun applyToClient(
        builder: OkHttpClient.Builder,
        baseDns: Dns = Dns.SYSTEM,
        allowPrivateEndpoints: Boolean = false,
    ): OkHttpClient.Builder {
        builder
            .followRedirects(false)
            .followSslRedirects(false)
            .proxySelector(NexoNetworkProxyProvider.proxySelector(TailscaleTrafficScope.CONNECTORS))
        if (allowPrivateEndpoints) return builder
        return builder
            .dns(
                Dns { hostname ->
                    val normalized = normalizeHost(hostname)
                    if (normalized.isEmpty() || isForbiddenLocalHostname(normalized)) {
                        throw ApiConnectorSsrfException("已阻止解析本机或内网域名")
                    }
                    if (NexoNetworkProxyProvider.shouldBypassLocalDns(normalized, TailscaleTrafficScope.CONNECTORS)) {
                        return@Dns NexoNetworkProxyProvider.tailnetDeferredAddresses(normalized)
                    }
                    val resolved = baseDns.lookup(hostname)
                    if (resolved.isEmpty() || resolved.any { !isPublicNetworkAddress(it) }) {
                        throw ApiConnectorSsrfException("目标域名解析到非公网地址，已阻止访问")
                    }
                    resolved
                },
            )
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val scheme = request.url.scheme.lowercase(Locale.ROOT)
                if (scheme != "http" && scheme != "https") {
                    throw ApiConnectorSsrfException("不允许非 HTTP(S) 协议连接")
                }
                val host = normalizeHost(request.url.host)
                if (host.isEmpty() || isForbiddenLocalHostname(host)) {
                    throw ApiConnectorSsrfException("已阻止连接本机或内网主机")
                }
                val route = chain.connection()?.route()
                val address = route?.socketAddress?.address
                val viaTailnetProxy = route?.proxy?.type() != Proxy.Type.DIRECT &&
                    NexoNetworkProxyProvider.shouldBypassLocalDns(host, TailscaleTrafficScope.CONNECTORS)
                if (!viaTailnetProxy && (address == null || !isPublicNetworkAddress(address))) {
                    throw ApiConnectorSsrfException("目标网络地址不属于公网范围，已阻止连接")
                }
                chain.proceed(request)
            }
    }

    internal fun normalizeHost(host: String): String =
        host.trim().trimEnd('.').removePrefix("[").removeSuffix("]").lowercase(Locale.ROOT)

    internal fun isForbiddenLocalHostname(normalizedHost: String): Boolean =
        normalizedHost == "localhost" ||
            normalizedHost.endsWith(".localhost") ||
            normalizedHost.endsWith(".local") ||
            normalizedHost.endsWith(".internal")

    private fun isIpLiteral(normalizedHost: String): Boolean =
        ':' in normalizedHost || normalizedHost.all { it in '0'..'9' || it == '.' }

    private const val MAX_URL_LENGTH = 4_096
}

class ApiConnectorSsrfException(message: String) : UnknownHostException(message)
