package io.github.mangi.nexo.agent.browser

import android.content.Context
import android.net.Uri
import android.util.Patterns
import java.util.Locale

private val AddressScheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
private val LoopbackAuthority = Regex("""^(?:localhost|127\.0\.0\.1|\[::1])(?::(\d{1,5}))?$""", RegexOption.IGNORE_CASE)
private val PrivateIpv4Authority = Regex(
    """^((?:10\.(?:\d{1,3}\.){2}\d{1,3})|(?:192\.168\.\d{1,3}\.\d{1,3})|(?:172\.(?:1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3}))(?::(\d{1,5}))?$""",
)

/** 内置浏览器搜索引擎配置，支持中文区域默认百度与快速切换。 */
enum class BrowserSearchEngine(
    val id: String,
    val label: String,
    val scheme: String,
    val authority: String,
    val path: String,
    val queryParam: String,
) {
    BAIDU("baidu", "百度", "https", "www.baidu.com", "/s", "wd"),
    BING_CN("bing_cn", "必应", "https", "cn.bing.com", "/search", "q"),
    GOOGLE("google", "Google", "https", "www.google.com", "/search", "q"),
    SOGOU("sogou", "搜狗", "https", "www.sogou.com", "/web", "query"),
    DUCKDUCKGO("duckduckgo", "DuckDuckGo", "https", "duckduckgo.com", "/", "q");

    fun buildSearchUrl(query: String): String = Uri.Builder()
        .scheme(scheme)
        .authority(authority)
        .path(path)
        .appendQueryParameter(queryParam, query)
        .build()
        .toString()

    companion object {
        fun defaultForLocale(locale: Locale = Locale.getDefault()): BrowserSearchEngine =
            if (locale.language.equals("zh", ignoreCase = true)) BAIDU else BING_CN

        fun fromId(id: String?): BrowserSearchEngine? =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) }
    }
}

/** 轻量 SharedPreferences 持久化用户所选搜索引擎（不新增 SQLite DB）。 */
object BrowserSearchEnginePrefs {
    internal const val PREFS_NAME = "nexo_browser_prefs"
    internal const val KEY_SEARCH_ENGINE = "search_engine"

    fun load(context: Context, locale: Locale = Locale.getDefault()): BrowserSearchEngine {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return BrowserSearchEngine.fromId(prefs.getString(KEY_SEARCH_ENGINE, null))
            ?: BrowserSearchEngine.defaultForLocale(locale)
    }

    fun save(context: Context, engine: BrowserSearchEngine) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SEARCH_ENGINE, engine.id)
            .apply()
    }
}

private fun isValidPrivateIpv4Authority(authority: String): Boolean {
    val match = PrivateIpv4Authority.matchEntire(authority) ?: return false
    val octets = match.groupValues[1].split('.')
    if (octets.size != 4 || octets.any { (it.toIntOrNull() ?: -1) !in 0..255 }) return false
    val portText = match.groupValues[2]
    return portText.isEmpty() || (portText.toIntOrNull() in 1..65535)
}

/** 地址栏输入才参与搜索判断，Agent 的导航工具仍按原始 URL 执行。 */
fun resolveBrowserAddress(
    input: String,
    searchEngine: BrowserSearchEngine = BrowserSearchEngine.defaultForLocale(),
): String? {
    val value = input.trim().takeIf { it.isNotEmpty() } ?: return null
    if (AddressScheme.containsMatchIn(value)) return value

    if (value.none(Char::isWhitespace)) {
        val loopback = Uri.parse("http://$value")
        val loopbackAuthority = loopback.encodedAuthority.orEmpty()
        val loopbackMatch = LoopbackAuthority.matchEntire(loopbackAuthority)
        if (loopbackMatch != null) {
            val portText = loopbackMatch.groupValues[1]
            val portValid = portText.isEmpty() || (portText.toIntOrNull() in 1..65535)
            if (portValid) return loopback.toString()
        }
        if (isValidPrivateIpv4Authority(loopbackAuthority)) {
            return loopback.toString()
        }

        val address = Uri.parse("https://$value")
        val authority = address.encodedAuthority.orEmpty()
        if (Patterns.WEB_URL.matcher(authority).matches()) {
            return address.toString()
        }
    }
    return searchEngine.buildSearchUrl(value)
}
