package io.github.mangi.nexo.data.provider

import io.github.mangi.nexo.data.model.WebToolsSettings
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Bind the search Bearer slot to a fixed HTTPS origin. Templates can never alter authority. */
fun webSearchReadSharedOrigin(settings: WebToolsSettings): String? {
    fun origin(raw: String): String? {
        val template = raw.trim()
        if (!template.startsWith("https://", ignoreCase = true) || template.any { it.isISOControl() || it == '\\' }) return null
        val authority = template.substringAfter("://").takeWhile { it != '/' && it != '?' && it != '#' }
        if (authority.any { it in "{}%@" }) return null
        val url = template.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) return null
        return url.newBuilder().encodedPath("/").query(null).build().toString()
    }
    val search = origin(settings.customSearch.url) ?: return null
    if (origin(settings.customFetch.url) != search) return null
    if (listOf(settings.customSearch.headersText, settings.customFetch.headersText).any { headers ->
        headers.lineSequence().any { it.substringBefore(':').trim().equals("Authorization", ignoreCase = true) }
    }) return null
    return search
}
