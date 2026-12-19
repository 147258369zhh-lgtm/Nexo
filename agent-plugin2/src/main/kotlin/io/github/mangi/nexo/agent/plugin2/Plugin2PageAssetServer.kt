package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream

object Plugin2PageAssetServer {
    const val ERROR_CODE_HEADER = "X-Nexo-Plugin-Error"

    fun resourceLoadDiagnostic(errorCode: Int?, host: String?): String =
        "WEBVIEW_LOAD_ERROR ${errorCode ?: -1}: ${host.orEmpty()}"

    enum class RequestFailure {
        INVALID_REQUEST,
        METHOD_NOT_ALLOWED,
        RESOURCE_NOT_ALLOWED,
        RESOURCE_UNAVAILABLE,
    }

    private val SAFE_CSP_ORIGIN = Regex("^https://(?:\\*\\.)?[a-z0-9.-]+(?::\\d{1,5})?$")

    const val PAGE_CSP =
        "script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; " +
            "connect-src 'self'; frame-src 'none'; worker-src 'self' blob:; object-src 'none'; base-uri 'none'; form-action 'self'"

    fun buildPageCsp(allowedOrigins: List<String> = emptyList()): String {
        val sanitized = allowedOrigins.mapNotNull(::sanitizeCspOrigin).distinct()
        val extra = if (sanitized.isEmpty()) "" else " " + sanitized.joinToString(" ")
        return "script-src 'self' 'unsafe-inline'; " +
            "style-src 'self' 'unsafe-inline'$extra; " +
            "img-src 'self' data: blob:$extra; " +
            "connect-src 'self'$extra; " +
            "frame-src 'none'; " +
            "worker-src 'self' blob:; " +
            "object-src 'none'; " +
            "base-uri 'none'; " +
            "form-action 'self'"
    }

    fun allowedOriginsForRecord(
        record: Plugin2Record?,
        permissions: MiniAppPermissionStore?,
    ): List<String> {
        if (record == null || record.manifest.network.allowedDomains.isEmpty()) return emptyList()
        if (permissions != null && !Plugin2RuntimeFenceEnforcer.isNetworkFetchGranted(record, permissions)) {
            return emptyList()
        }
        return record.manifest.network.allowedDomains.mapNotNull { domain ->
            val normalized = io.github.zhh_lgtm.nexo.kernel.api.PluginRuntimeFence.normalizeDomainPattern(domain)
                ?: return@mapNotNull null
            sanitizeCspOrigin("https://$normalized")
        }.distinct()
    }

    private fun sanitizeCspOrigin(raw: String): String? {
        val trimmed = raw.trim().lowercase().trimEnd('/')
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it == ';' || it == ',' || it.isISOControl() }) {
            return null
        }
        val candidate = if (trimmed.startsWith("https://")) trimmed else "https://$trimmed"
        return candidate.takeIf { SAFE_CSP_ORIGIN.matches(it) }
    }

    fun serveSdkAsset(
        appContext: Context,
        assetName: String,
        dynamicCssVars: String,
    ): WebResourceResponse? {
        val clean = assetName.substringBefore('?').substringBefore('#')
        if (clean.contains('/') || clean.contains("..")) return null
        return runCatching {
            val bytes = appContext.assets.open("nexo-plugin-ui/$clean").use { it.readBytes() }
            val finalBytes = if (clean == "theme.css" && dynamicCssVars.isNotBlank()) {
                (dynamicCssVars + "\n" + String(bytes, Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
            } else bytes
            WebResourceResponse(
                mimeTypeForName(clean),
                "utf-8",
                200,
                "OK",
                mapOf("Cache-Control" to "no-store"),
                ByteArrayInputStream(finalBytes),
            )
        }.getOrNull()
    }

    fun servePluginFile(
        file: File,
        allowedOrigins: List<String> = emptyList(),
    ): WebResourceResponse {
        if (!file.isFile) {
            return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }
        return WebResourceResponse(
            mimeTypeForName(file.name),
            "utf-8",
            200,
            "OK",
            mapOf(
                "Cache-Control" to "no-store",
                "Content-Security-Policy" to buildPageCsp(allowedOrigins),
                "X-Content-Type-Options" to "nosniff",
            ),
            FileInputStream(file),
        )
    }

    fun blockedPageRequest(reason: RequestFailure): WebResourceResponse = WebResourceResponse(
        "text/plain", "utf-8", 403, "Forbidden",
        mapOf(ERROR_CODE_HEADER to reason.name, "Cache-Control" to "no-store"),
        ByteArrayInputStream(ByteArray(0)),
    )

    fun mimeTypeForName(name: String): String =
        io.github.mangi.nexo.agent.browser.BrowserLocalPreviewPolicy.mimeTypeForName(name)
}
