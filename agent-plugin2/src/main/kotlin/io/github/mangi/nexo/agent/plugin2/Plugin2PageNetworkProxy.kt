package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.browser.webViewAssetMimeType
import android.webkit.WebResourceResponse
import io.github.mangi.nexo.agent.web.WebHttpResponse
import io.github.zhh_lgtm.nexo.kernel.api.PluginRuntimeFence
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

sealed interface SubresourceProxyDecision {
    data class Allowed(val uri: URI) : SubresourceProxyDecision
    data class Blocked(
        val host: String,
        val reasonCode: String,
        val response: WebResourceResponse,
    ) : SubresourceProxyDecision
}

/** WebView-specific interception, approval notices and response headers. */
object Plugin2PageNetworkProxy {
    fun evaluateSubresource(
        record: Plugin2Record?,
        permissions: MiniAppPermissionStore?,
        rawUrl: String,
        isForMainFrame: Boolean,
        method: String,
    ): SubresourceProxyDecision {
        val parsed = runCatching { URI(rawUrl.trim()) }.getOrNull()
        val host = parsed?.host?.lowercase(Locale.ROOT).orEmpty()
        if (isForMainFrame) {
            return blockedDecision(host, Plugin2PageAssetServer.RequestFailure.RESOURCE_NOT_ALLOWED.name)
        }
        if (!method.equals("GET", ignoreCase = true)) {
            return blockedDecision(host, Plugin2PageAssetServer.RequestFailure.METHOD_NOT_ALLOWED.name)
        }
        if (record == null || permissions == null || parsed == null || host.isBlank()) {
            return blockedDecision(host, Plugin2PageAssetServer.RequestFailure.RESOURCE_NOT_ALLOWED.name)
        }
        if (!parsed.scheme.equals("https", ignoreCase = true)) {
            return blockedDecision(host, "PLUGIN2_HTTPS_REQUIRED")
        }
        if (record.manifest.network.allowedDomains.isEmpty()) {
            return blockedDecision(host, "PLUGIN2_DOMAIN_NOT_DECLARED")
        }
        // WebView subresource proxying ALWAYS requires an explicit declared public domain match (SSRF-safe).
        val strictDomainFence = PluginRuntimeFence(
            trustTier = PluginTrustTier.THIRD_PARTY_IMPORTED,
            allowedDomains = record.manifest.network.allowedDomains.toSet(),
        )
        if (!strictDomainFence.isDomainAllowed(host)) {
            return blockedDecision(host, "PLUGIN2_DOMAIN_NOT_DECLARED")
        }
        val uri = try {
            Plugin2RuntimeFenceEnforcer.enforceNetworkUrl(record, rawUrl, permissions)
        } catch (denied: Plugin2InvocationDenied) {
            return blockedDecision(host, denied.code)
        } catch (_: Throwable) {
            return blockedDecision(host, Plugin2PageAssetServer.RequestFailure.RESOURCE_NOT_ALLOWED.name)
        }
        return SubresourceProxyDecision.Allowed(uri)
    }

    fun proxySubresource(
        record: Plugin2Record?,
        permissions: MiniAppPermissionStore?,
        rawUrl: String,
        isForMainFrame: Boolean,
        method: String,
        isolatedOrigin: String,
        requestHeaders: Map<String, String> = emptyMap(),
        onBlocked: ((host: String, reasonCode: String) -> Unit)? = null,
        httpFetcher: ((url: String, headers: Map<String, String>) -> WebHttpResponse)? = null,
    ): WebResourceResponse {
        val initial = evaluateSubresource(record, permissions, rawUrl, isForMainFrame, method)
        if (initial is SubresourceProxyDecision.Blocked) {
            if (initial.host.isNotBlank()) onBlocked?.invoke(initial.host, initial.reasonCode)
            return initial.response
        }
        val safeHeaders = linkedMapOf<String, String>()
        requestHeaders.forEach { (k, v) ->
            val lower = k.lowercase(Locale.ROOT)
            if (lower in setOf("accept", "accept-language", "if-none-match", "if-modified-since")) {
                safeHeaders[k] = v
            }
        }
        var currentUrl = (initial as SubresourceProxyDecision.Allowed).uri.toString()
        val visited = hashSetOf<String>()
        return runCatching {
            for (hop in 0..Plugin2NetworkTransport.MAX_REDIRECT_HOPS) {
                if (!visited.add(currentUrl)) {
                    return@runCatching blockedResponse("PLUGIN2_NETWORK_REDIRECT_LOOP")
                }
                val resp = if (httpFetcher != null) {
                    httpFetcher(currentUrl, safeHeaders)
                } else {
                    Plugin2NetworkTransport.getSubresource(currentUrl, safeHeaders)
                }
                if (Plugin2NetworkTransport.isRedirect(resp.status)) {
                    if (hop >= Plugin2NetworkTransport.MAX_REDIRECT_HOPS) {
                        return@runCatching blockedResponse("PLUGIN2_NETWORK_REDIRECT_LIMIT")
                    }
                    val location = Plugin2NetworkTransport.headerIgnoreCase(resp.headers, "location")
                        ?: return@runCatching blockedResponse("PLUGIN2_NETWORK_REDIRECT_INVALID")
                    val resolved = currentUrl.toHttpUrlOrNull()?.resolve(location)?.toString()
                        ?: return@runCatching blockedResponse("PLUGIN2_NETWORK_REDIRECT_INVALID")
                    val nextDecision = evaluateSubresource(record, permissions, resolved, isForMainFrame = false, method = "GET")
                    if (nextDecision is SubresourceProxyDecision.Blocked) {
                        if (nextDecision.host.isNotBlank()) onBlocked?.invoke(nextDecision.host, nextDecision.reasonCode)
                        return@runCatching nextDecision.response
                    }
                    currentUrl = (nextDecision as SubresourceProxyDecision.Allowed).uri.toString()
                    continue
                }
                val rawCt = resp.contentType?.trim().orEmpty()
                val mime = rawCt.substringBefore(';').trim().ifBlank {
                    webViewAssetMimeType(currentUrl.substringBefore('?').substringAfterLast('/'))
                }
                val charset = rawCt.substringAfter("charset=", "").substringBefore(';').trim().ifBlank { "utf-8" }
                val outHeaders = linkedMapOf(
                    "Access-Control-Allow-Origin" to isolatedOrigin,
                    "X-Content-Type-Options" to "nosniff",
                    "Cache-Control" to (Plugin2NetworkTransport.headerIgnoreCase(resp.headers, "cache-control") ?: "public, max-age=300"),
                )
                Plugin2NetworkTransport.headerIgnoreCase(resp.headers, "etag")?.let { outHeaders["ETag"] = it }
                Plugin2NetworkTransport.headerIgnoreCase(resp.headers, "last-modified")?.let { outHeaders["Last-Modified"] = it }
                val status = resp.status.coerceIn(100, 599)
                val reason = if (status in 200..299) "OK" else "HTTP $status"
                return@runCatching WebResourceResponse(
                    mime,
                    charset,
                    status,
                    reason,
                    outHeaders,
                    ByteArrayInputStream(resp.bytes),
                )
            }
            blockedResponse("PLUGIN2_NETWORK_REDIRECT_LIMIT")
        }.getOrElse {
            Plugin2PageAssetServer.blockedPageRequest(Plugin2PageAssetServer.RequestFailure.RESOURCE_UNAVAILABLE)
        }
    }

    private fun blockedDecision(host: String, code: String): SubresourceProxyDecision.Blocked =
        SubresourceProxyDecision.Blocked(host, code, blockedResponse(code))

    private fun blockedResponse(code: String): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "utf-8",
        403,
        "Forbidden",
        mapOf(Plugin2PageAssetServer.ERROR_CODE_HEADER to code, "Cache-Control" to "no-store"),
        ByteArrayInputStream(ByteArray(0)),
    )
}
