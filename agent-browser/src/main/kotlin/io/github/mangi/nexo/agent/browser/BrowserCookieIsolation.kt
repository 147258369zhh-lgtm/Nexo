package io.github.mangi.nexo.agent.browser

import android.app.Application
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.security.MessageDigest
import java.net.URI
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Redacted summary of cookies visible to a URL.
 * Exposes ONLY host, cookie names, and count; raw cookie values are NEVER surfaced to the model.
 */
data class BrowserCookieSummary(
    val host: String,
    val cookieNames: List<String>,
    val count: Int,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("host", host)
        .put("cookie_names", JSONArray(cookieNames))
        .put("count", count)
}

/**
 * Enforces the hard boundary between the main-process Agent Browser and the isolated
 * `:plugin_login` WebView data directory (`nexo_plugin_login`).
 */
object BrowserCookieIsolation {
    const val PLUGIN_LOGIN_DATA_SUFFIX = "nexo_plugin_login"
    const val PLUGIN_LOGIN_PROCESS_SUFFIX = ":plugin_login"
    const val PLUGIN_LOCAL_HOST_SUFFIX = "plugin.nexo.local"
    const val MAX_COOKIE_NAMES = 100
    private const val MAX_COOKIE_NAME_LENGTH = 80

    val MAIN_BROWSER_FORBIDDEN_HOSTS: Set<String> = setOf(
        PLUGIN_LOCAL_HOST_SUFFIX,
        "*.$PLUGIN_LOCAL_HOST_SUFFIX",
    )

    @Volatile
    internal var processNameOverrideForTests: String? = null

    /** Assign a fresh WebView to an account before it loads content or accesses WebView storage. */
    fun assignAccountProfile(webView: WebView, accountId: String) {
        assignAccountProfile(
            accountId = accountId,
            isSupported = { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) },
            assign = { name -> WebViewCompat.setProfile(webView, name) },
        )
    }

    internal fun assignAccountProfile(
        accountId: String,
        isSupported: () -> Boolean,
        assign: (String) -> Unit,
    ) {
        require(accountId.isNotBlank()) { "Account ID must not be blank" }
        check(isSupported()) { "WebView account isolation is unavailable" }
        val digest = MessageDigest.getInstance("SHA-256").digest(accountId.toByteArray(Charsets.UTF_8))
        val name = "nexo_account_" + digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        assign(name)
    }

    fun isPluginLoginProcess(processName: String?): Boolean {
        val value = processName?.trim().orEmpty()
        return value.isNotEmpty() && (value == PLUGIN_LOGIN_PROCESS_SUFFIX || value.endsWith(PLUGIN_LOGIN_PROCESS_SUFFIX))
    }

    fun currentProcessName(): String? =
        processNameOverrideForTests ?: runCatching { Application.getProcessName() }.getOrNull()

    fun assertMainBrowserProcess(processName: String?) {
        check(!isPluginLoginProcess(processName)) {
            "Main agent browser must not run inside $PLUGIN_LOGIN_PROCESS_SUFFIX " +
                "(data suffix=$PLUGIN_LOGIN_DATA_SUFFIX, process=${processName.orEmpty()})"
        }
    }

    fun requireMainBrowserProcess() = assertMainBrowserProcess(currentProcessName())

    fun isForbiddenMainBrowserHost(host: String?): Boolean {
        val normalized = host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT).orEmpty()
        return normalized.isNotEmpty() &&
            (normalized == PLUGIN_LOCAL_HOST_SUFFIX || normalized.endsWith(".$PLUGIN_LOCAL_HOST_SUFFIX"))
    }

    fun isForbiddenMainBrowserUrl(url: String?): Boolean {
        val raw = url?.trim().orEmpty()
        return raw.isNotEmpty() && isForbiddenMainBrowserHost(extractHost(raw))
    }

    /** Parses a `Cookie` header string into names + count ONLY, discarding every cookie value. */
    fun summarizeCookieHeader(url: String, rawCookieHeader: String?): BrowserCookieSummary {
        val host = extractHost(url)
        if (rawCookieHeader.isNullOrBlank()) return BrowserCookieSummary(host, emptyList(), 0)
        val names = LinkedHashSet<String>()
        rawCookieHeader.split(';').forEach { segment ->
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) return@forEach
            val eqIndex = trimmed.indexOf('=')
            val rawName = if (eqIndex >= 0) trimmed.substring(0, eqIndex) else trimmed
            val cleanName = rawName.filterNot(Char::isISOControl).trim().take(MAX_COOKIE_NAME_LENGTH)
            if (cleanName.isNotEmpty()) names.add(cleanName)
        }
        val total = names.size
        val limited = if (total > MAX_COOKIE_NAMES) names.take(MAX_COOKIE_NAMES) else names.toList()
        return BrowserCookieSummary(host = host, cookieNames = limited, count = total)
    }

    fun extractCookieSummary(
        url: String,
        cookieLookup: (String) -> String? = { target ->
            runCatching { CookieManager.getInstance().getCookie(target) }.getOrNull()
        },
    ): BrowserCookieSummary {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || isForbiddenMainBrowserUrl(trimmed)) {
            return BrowserCookieSummary(extractHost(trimmed), emptyList(), 0)
        }
        return summarizeCookieHeader(trimmed, runCatching { cookieLookup(trimmed) }.getOrNull())
    }

    internal fun extractHost(url: String): String {
        val raw = url.trim()
        if (raw.isEmpty()) return ""
        val parsed = runCatching { URI(raw).host }.getOrNull()
        if (!parsed.isNullOrBlank()) return parsed.lowercase(Locale.ROOT)
        val afterScheme = raw.substringAfter("://", missingDelimiterValue = "")
        if (afterScheme.isEmpty()) return ""
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        val hostPart = authority.substringAfterLast('@')
        return if (hostPart.startsWith('[')) hostPart.substringBefore(']') + "]" else hostPart.substringBefore(':')
            .lowercase(Locale.ROOT)
    }

    internal fun isLoopbackHost(host: String?): Boolean {
        val clean = host?.trim()?.removePrefix("[")?.removeSuffix("]")?.lowercase(Locale.ROOT).orEmpty()
        return clean == "localhost" || clean == "127.0.0.1" || clean == "::1"
    }

    internal fun isLoopbackOAuthCallback(uri: Uri?): Boolean =
        uri != null && uri.scheme.equals("http", ignoreCase = true) && isLoopbackHost(uri.host)

    internal fun normalizeBareAddress(url: String): String {
        val value = url.trim()
        if (value.isBlank() || "://" in value) return value
        val hostCandidate = if (value.startsWith("[")) {
            value.substringBefore(']') + "]"
        } else {
            value.substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':')
        }
        val scheme = if (isLoopbackHost(hostCandidate)) "http" else "https"
        return "$scheme://$value"
    }
}
