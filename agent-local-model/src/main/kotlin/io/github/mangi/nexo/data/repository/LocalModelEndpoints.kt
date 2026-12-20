package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.model.ModelHttpTransport
import io.github.mangi.nexo.data.model.ProviderEndpoint
import io.github.mangi.nexo.data.model.ProviderSetting
import java.net.URI
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun localServiceEndpoint(raw: String): String {
    val cleaned = raw.trim().trimEnd('/')
    val uri = runCatching { URI(cleaned) }.getOrNull()
    require(uri?.scheme in setOf("http", "https") && !uri?.host.isNullOrBlank()) {
        "本地服务地址必须是有效的 HTTP(S) 地址"
    }
    val url = requireNotNull(cleaned.toHttpUrlOrNull())
    require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
    val host = url.host
    val numericV4 = host.split('.').let { parts ->
        parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.all { it in '0'..'9' } && (part.toIntOrNull() ?: -1) in 0..255
        }
    }
    require(ProviderEndpoint.isLocalOrPrivate(cleaned) &&
        (numericV4 || host == "localhost" || host.endsWith(".local") || ':' in host)) {
        "为保护隐私，本地模型服务应使用回环或私有网络地址"
    }
    require(url.isHttps || ModelHttpTransport.isLoopbackHttp(url)) {
        "非本机模型服务必须使用 HTTPS"
    }
    return cleaned
}

internal fun requireMatchingProvider(endpoint: String, provider: ProviderSetting?) {
    if (provider == null) return
    val base = localServiceEndpoint(provider.baseUrl).removeSuffix("/chat/completions").trimEnd('/')
    val expected = localServiceEndpoint(endpoint).removeSuffix("/chat/completions").trimEnd('/')
    require(base.toHttpUrlOrNull() == expected.toHttpUrlOrNull()) { "本地服务地址与已绑定服务商不一致" }
}

fun endpointRequiresLocalNetworkPermission(endpoint: String): Boolean {
    if (!ProviderEndpoint.isLocalOrPrivate(endpoint)) return false
    val host = runCatching { URI(endpoint.trim()).host }
        .getOrNull()
        ?.removeSurrounding("[", "]")
        ?.lowercase()
        ?: return false
    return host != "localhost" &&
        host != "::1" &&
        !host.startsWith("127.")
}
