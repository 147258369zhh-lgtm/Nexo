package io.github.mangi.nexo.agent.plugin2

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Locale

private const val MAX_LOGIN_URL_CHARS = 8_192
private const val MAX_LOGIN_ORIGINS = 16
private const val MAX_COOKIE_NAMES = 32
private const val MAX_COOKIE_NAME_CHARS = 128
private const val MAX_COOKIE_HEADER_BYTES = 32_768
private const val MAX_COOKIE_HEADER_FIELDS = 128
private const val MAX_COOKIE_VALUE_BYTES = 4_096
private val COOKIE_NAME = Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")
private val HOST_LABEL = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
private val ENCODED_PATH_ALIAS = Regex("%(?:2e|2f|5c|25)", RegexOption.IGNORE_CASE)

/** Installed plugin declaration, independent of untrusted JavaScript request parameters. */
data class Plugin2LoginDeclaration(
    val allowedOrigins: Set<String>,
    val cookieUrl: String?,
    val cookieNames: Set<String>,
    val callbackUrl: String?,
) {
    init {
        loginRequire(allowedOrigins.size in 1..MAX_LOGIN_ORIGINS)
        allowedOrigins.forEach { loginRequire(loginUrl(it)?.let { url -> url.isOrigin && url.origin == it } == true) }
        validateCookieNames(cookieNames)
        loginRequire(cookieNames.isEmpty() || cookieUrl != null)
        cookieUrl?.let { raw ->
            val parsed = requireLoginUrl(raw)
            loginRequire(parsed.origin in allowedOrigins && parsed.uri.rawQuery == null && parsed.uri.rawFragment == null)
        }
        callbackUrl?.let { raw ->
            val parsed = requireLoginUrl(raw)
            loginRequire(parsed.origin in allowedOrigins && parsed.uri.rawQuery == null && parsed.uri.rawFragment == null)
        }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("allowedOrigins", JSONArray(allowedOrigins.sorted()))
        .put("cookieNames", JSONArray(cookieNames.sorted()))
        .apply {
            cookieUrl?.let { put("cookieUrl", it) }
            callbackUrl?.let { put("callbackUrl", it) }
        }

    companion object {
        fun parse(value: JSONObject): Plugin2LoginDeclaration {
            val rawOrigins = stringSet(value.opt("allowedOrigins"), MAX_LOGIN_ORIGINS)
            loginRequire(rawOrigins.isNotEmpty())
            val origins = rawOrigins.map { raw ->
                val parsed = requireLoginUrl(raw)
                loginRequire(parsed.isOrigin)
                parsed.origin
            }.toSet()
            val cookieNames = stringSet(value.opt("cookieNames"), MAX_COOKIE_NAMES, optional = true)
            validateCookieNames(cookieNames)
            return Plugin2LoginDeclaration(
                allowedOrigins = origins,
                cookieUrl = optionalUrl(value, "cookieUrl"),
                cookieNames = cookieNames,
                callbackUrl = optionalUrl(value, "callbackUrl"),
            )
        }
    }
}

/** Every successful result remains bound to the installed declaration and this request. */
class Plugin2LoginPolicy(
    val declaration: Plugin2LoginDeclaration,
    val startUrl: String,
    val requestedCookieNames: Set<String>,
) {
    init {
        val start = requireLoginUrl(startUrl)
        loginRequire(start.origin in declaration.allowedOrigins)
        validateCookieNames(requestedCookieNames)
        loginRequire(declaration.cookieNames.containsAll(requestedCookieNames))
        loginRequire(requestedCookieNames.isEmpty() || declaration.cookieUrl != null)
    }

    /** Cookie scope is fixed by the manifest, never by the final redirected page. */
    val cookieUrl: String?
        get() = declaration.cookieUrl.takeIf { requestedCookieNames.isNotEmpty() }

    fun allowsNavigation(url: String): Boolean =
        loginUrl(url)?.origin in declaration.allowedOrigins

    fun matchesSuccess(url: String): Boolean {
        val target = loginUrl(url) ?: return false
        val callback = declaration.callbackUrl?.let(::loginUrl) ?: return false
        return target.origin in declaration.allowedOrigins && target.origin == callback.origin &&
            target.uri.rawPath.orEmpty().ifEmpty { "/" } == callback.uri.rawPath.orEmpty().ifEmpty { "/" }
    }

    fun mayComplete(url: String): Boolean =
        allowsNavigation(url) && (declaration.callbackUrl == null || matchesSuccess(url))

    fun validateResult(finalUrl: String, cookiesJson: String): JSONObject {
        loginRequire(mayComplete(finalUrl) && cookiesJson.length <= 65_536)
        val cookies = JSONObject(cookiesJson)
        val names = cookies.keys()
        while (names.hasNext()) {
            val name = names.next()
            val value = cookies.opt(name)
            loginRequire(name in requestedCookieNames && value is String && value.none(Char::isISOControl) &&
                value.toByteArray(StandardCharsets.UTF_8).size <= MAX_COOKIE_VALUE_BYTES)
        }
        return JSONObject().put("cancelled", false).put("finalUrl", finalUrl).put("cookies", cookies)
    }

    /** A missing name list grants no cookie access; raw values are neither decoded nor split on '='. */
    fun extractCookies(raw: String): JSONObject {
        val output = JSONObject()
        if (requestedCookieNames.isEmpty()) return output
        loginRequire(raw.toByteArray(StandardCharsets.UTF_8).size <= MAX_COOKIE_HEADER_BYTES)
        loginRequire(raw.none { it == '\r' || it == '\n' || it == '\u0000' || (it.isISOControl() && it != '\t') })
        val seen = HashSet<String>()
        val segments = raw.split(';').filter(String::isNotBlank)
        loginRequire(segments.size <= MAX_COOKIE_HEADER_FIELDS)
        segments.forEach { segment ->
            val part = segment.trimStart(' ', '\t')
            val equals = part.indexOf('=')
            loginRequire(equals > 0)
            val name = part.substring(0, equals)
            loginRequire(validCookieName(name) && seen.add(name))
            if (name in requestedCookieNames) {
                val value = part.substring(equals + 1)
                loginRequire(value.none(Char::isISOControl) && value.toByteArray(StandardCharsets.UTF_8).size <= MAX_COOKIE_VALUE_BYTES)
                output.put(name, value)
            }
        }
        return output
    }

    fun toJson(): JSONObject = JSONObject()
        .put("declaration", declaration.toJson())
        .put("startUrl", startUrl)
        .put("requestedCookieNames", JSONArray(requestedCookieNames.sorted()))

    companion object {
        fun create(declaration: Plugin2LoginDeclaration?, params: JSONObject): Plugin2LoginPolicy {
            loginRequire(declaration != null)
            val installed = requireNotNull(declaration)
            val startUrl = requiredString(params.opt("url"))
            val requested = stringSet(params.opt("extractCookieNames"), MAX_COOKIE_NAMES, optional = true)
            val successHost = optionalString(params, "successHost")
            val successPath = optionalString(params, "successPath")
            if (!successHost.isNullOrEmpty() || !successPath.isNullOrEmpty()) {
                val callback = installed.callbackUrl?.let(::requireLoginUrl)
                loginRequire(callback != null)
                successHost?.takeIf(String::isNotEmpty)?.let { host ->
                    loginRequire(host == requireNotNull(callback).uri.host.lowercase(Locale.ROOT))
                }
                successPath?.takeIf(String::isNotEmpty)?.let { path ->
                    loginRequire(path == requireNotNull(callback).uri.rawPath.orEmpty().ifEmpty { "/" })
                }
            }
            return Plugin2LoginPolicy(installed, startUrl, requested)
        }

        fun fromJson(value: JSONObject): Plugin2LoginPolicy {
            val rawDeclaration = value.opt("declaration") as? JSONObject
            loginRequire(rawDeclaration != null)
            return Plugin2LoginPolicy(
                declaration = Plugin2LoginDeclaration.parse(requireNotNull(rawDeclaration)),
                startUrl = requiredString(value.opt("startUrl")),
                requestedCookieNames = stringSet(value.opt("requestedCookieNames"), MAX_COOKIE_NAMES),
            )
        }
    }
}

private data class LoginUrl(val uri: URI, val origin: String) {
    val isOrigin: Boolean
        get() = uri.rawPath.orEmpty() in setOf("", "/") && uri.rawQuery == null && uri.rawFragment == null
}

private fun loginUrl(raw: String): LoginUrl? {
    if (raw.isEmpty() || raw.length > MAX_LOGIN_URL_CHARS || raw != raw.trim() ||
        raw.any { it.isISOControl() || it == '\\' }) return null
    return runCatching {
        val uri = URI(raw)
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.isOpaque || uri.rawUserInfo != null ||
            uri.port !in setOf(-1, 443)) return null
        val authority = uri.rawAuthority ?: return null
        if (authority.any { it.code > 127 || it in "%@[]" }) return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (host.length > 253 || host.endsWith('.') || !host.split('.').all(HOST_LABEL::matches)) return null
        if (!authority.equals(host, ignoreCase = true) && !authority.equals("$host:443", ignoreCase = true)) return null
        val path = uri.rawPath.orEmpty().ifEmpty { "/" }
        if (!path.startsWith('/') || ENCODED_PATH_ALIAS.containsMatchIn(path) ||
            uri.normalize().rawPath.orEmpty().ifEmpty { "/" } != path) return null
        LoginUrl(uri, "https://$host")
    }.getOrNull()
}

private fun requireLoginUrl(value: String): LoginUrl =
    loginUrl(value) ?: throw IllegalArgumentException("PLUGIN2_LOGIN_URL_INVALID")

private fun optionalUrl(value: JSONObject, name: String): String? = optionalString(value, name)?.also { requireLoginUrl(it) }

private fun optionalString(value: JSONObject, name: String): String? {
    val raw = value.opt(name)
    if (raw == null || raw === JSONObject.NULL) return null
    return requiredString(raw)
}

private fun requiredString(value: Any?): String {
    loginRequire(value is String)
    return value as String
}

private fun stringSet(value: Any?, maximum: Int, optional: Boolean = false): Set<String> {
    if (optional && (value == null || value === JSONObject.NULL)) return emptySet()
    loginRequire(value is JSONArray)
    val values = value as JSONArray
    loginRequire(values.length() <= maximum)
    val result = LinkedHashSet<String>()
    for (index in 0 until values.length()) loginRequire(result.add(requiredString(values.opt(index))))
    return result
}

private fun validateCookieNames(names: Set<String>) {
    loginRequire(names.size <= MAX_COOKIE_NAMES && names.all(::validCookieName))
}

private fun validCookieName(value: String): Boolean = value.length in 1..MAX_COOKIE_NAME_CHARS && COOKIE_NAME.matches(value)

private fun loginRequire(value: Boolean) {
    if (!value) throw IllegalArgumentException("PLUGIN2_LOGIN_POLICY_INVALID")
}
