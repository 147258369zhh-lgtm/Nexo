package io.github.mangi.nexo.agent.web

import java.net.InetAddress
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup

data class WebPageBundle(val url: String, val html: String, val scripts: Map<String, String>)

fun interface WebPageRenderer {
    suspend fun render(bundle: WebPageBundle): String?
}

internal fun isUnresolvedWebShell(document: WebPageDocument, html: String): Boolean {
    if (document.format != "html" || !html.contains("<script", ignoreCase = true)) return false
    val content = document.content.trim().lowercase().trimEnd('.', '…', ' ', '。')
    return content in setOf("", "loading", "please wait", "加载中", "正在加载", "请稍候")
}

internal fun isPublicWebAddress(address: InetAddress): Boolean {
    if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress ||
        address.isAnyLocalAddress || address.isMulticastAddress) return false
    val bytes = address.address.map { it.toInt() and 255 }
    return when (bytes.size) {
        4 -> bytes[0] in 1..223 && !(bytes[0] == 100 && bytes[1] in 64..127) &&
            !(bytes[0] == 198 && bytes[1] in 18..19)
        16 -> bytes[0] in 32..63
        else -> false
    }
}

/** Never delegate networking to the guest. Fetch only a bounded set of scripts with the same anonymous client. */
internal suspend fun WebHttpTransport.renderShell(
    renderer: WebPageRenderer, document: WebPageDocument, html: String,
): WebPageDocument? {
    if (document.format != "html" || document.truncated || document.content.length > 180 ||
        html.length > 512_000 || !html.contains("<script", true)) return null
    val url = validatePageUrl(document.url) ?: return null
    val dom = Jsoup.parse(html, document.url)
    if (dom.selectFirst("input[type=password], form#challenge-form, [data-sitekey], iframe[src*=captcha]") != null ||
        html.contains("cf-chl-", true) || html.contains("captcha", true)) return null
    val scripts = linkedMapOf<String, String>()
    val deadline = System.nanoTime() + 6_000_000_000L
    var remainingBytes = 768 * 1024
    for (node in dom.select("script[src]").take(6)) {
        val script = validatePageUrl(node.absUrl("src")) ?: continue
        if (script.host != url.host || script.port != url.port || script.toString() in scripts) continue
        val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
        if (remainingMs <= 0 || remainingBytes <= 0) break
        val fetched = try {
            request(script.toString(), followRedirects = false, maxBytes = remainingBytes, timeoutMillis = remainingMs)
        } catch (e: WebRequestException) {
            if (e.code == "WEB_CANCELLED") throw e
            continue
        }
        remainingBytes -= fetched.bytes.size
        if (fetched.status == 200 && !fetched.truncated &&
            fetched.contentType?.substringBefore(';')?.lowercase() in setOf("text/javascript", "application/javascript")) {
            scripts[script.toString()] = fetched.bytes.toString(Charsets.UTF_8)
        }
    }
    ensureActive()
    val rendered = renderer.render(WebPageBundle(url.toString(), html, scripts)) ?: return null
    ensureActive()
    return WebPageContent.extract(rendered, "text/html", document.url, ensureActive = ::ensureActive)
        .takeIf { it.content.isNotBlank() && it.content != document.content }
}

private fun validatePageUrl(raw: String) = raw.toHttpUrlOrNull()?.takeIf {
    it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.fragment == null &&
        it.host.contains('.') && !it.host.last().isDigit() &&
        !it.host.endsWith(".local") && !it.host.endsWith(".internal") && !it.host.endsWith(".ts.net")
}
