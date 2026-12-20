package io.github.mangi.nexo.ui.components

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.util.Locale

/**
 * Serves bundled offline WebGL/3D & charting libraries (Three.js UMD/ESM, OrbitControls, ECharts)
 * for both our dedicated `https://nexo-weblibs.invalid/...` origin and common public CDN URLs
 * (`cdn.jsdelivr.net`, `unpkg.com`, `cdnjs.cloudflare.com`, `esm.sh`, `cdn.bootcdn.net`, etc.)
 * so LLM-generated Three.js 3D scenes and charts render instantaneously offline without CDN failures.
 */
internal object OfflineWebLibInterceptor {
    internal const val LOCAL_ORIGIN = "https://nexo-weblibs.invalid"
    internal const val ASSET_THREE_UMD = "web-libs/three.min.js"
    internal const val ASSET_ORBIT_UMD = "web-libs/OrbitControls.js"
    internal const val ASSET_THREE_ESM = "web-libs/three.module.min.js"
    internal const val ASSET_ORBIT_ESM = "web-libs/OrbitControls.module.js"
    internal const val ASSET_ECHARTS = "web-libs/echarts.simple.min.js"

    private val knownCdnHosts = setOf(
        "nexo-weblibs.invalid",
        "cdn.jsdelivr.net",
        "fastly.jsdelivr.net",
        "gcore.jsdelivr.net",
        "unpkg.com",
        "cdnjs.cloudflare.com",
        "esm.sh",
        "cdn.skypack.dev",
        "cdn.bootcdn.net",
        "cdn.staticfile.org",
        "cdn.staticfile.net",
        "lib.baomitu.com",
        "registry.npmmirror.com",
    )

    internal fun matchOfflineAsset(rawUrl: String): String? {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "https" && scheme != "http") return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (host !in knownCdnHosts) return null

        val path = uri.path.orEmpty().lowercase(Locale.ROOT)
        val query = uri.query.orEmpty().lowercase(Locale.ROOT)

        if (host == "nexo-weblibs.invalid") {
            return when (path) {
                "/mermaid/mermaid-11.17.2.min.js" -> MERMAID_LIBRARY
                "/mermaid/render.js" -> MERMAID_BOOTSTRAP
                "/three.min.js", "/three.js" -> ASSET_THREE_UMD
                "/orbitcontrols.js", "/orbitcontrols.min.js" -> ASSET_ORBIT_UMD
                "/three.module.min.js", "/three.module.js" -> ASSET_THREE_ESM
                "/orbitcontrols.module.js" -> ASSET_ORBIT_ESM
                "/echarts.simple.min.js", "/echarts.min.js" -> ASSET_ECHARTS
                else -> null
            }
        }

        // OrbitControls (ESM vs UMD)
        if (path.contains("orbitcontrols") && (path.endsWith(".js") || path.endsWith(".mjs"))) {
            val isModule = path.contains("/jsm/") || path.contains("/addons/") || path.endsWith(".mjs") || query.contains("module")
            return if (isModule) ASSET_ORBIT_ESM else ASSET_ORBIT_UMD
        }

        // Three.js core (ESM vs UMD)
        if (path.contains("three")) {
            val fileName = path.substringAfterLast('/')
            if (fileName == "three.module.js" || fileName == "three.module.min.js" || fileName == "three.mjs" ||
                (host == "esm.sh" && (path.endsWith("/three") || Regex("^/three@[0-9.^~-]+$").matches(path)))
            ) {
                return ASSET_THREE_ESM
            }
            if (fileName == "three.js" || fileName == "three.min.js" || fileName == "three.cjs") {
                return ASSET_THREE_UMD
            }
        }

        // ECharts bundle
        if (path.contains("echarts")) {
            val fileName = path.substringAfterLast('/')
            if (fileName == "echarts.min.js" || fileName == "echarts.js" ||
                fileName == "echarts.simple.min.js" || fileName == "echarts.common.min.js"
            ) {
                return ASSET_ECHARTS
            }
        }

        return null
    }

    fun interceptIfBundled(context: Context, request: WebResourceRequest): WebResourceResponse? {
        if (!request.method.equals("GET", ignoreCase = true)) return null
        val url = request.url?.toString() ?: return null
        val assetPath = matchOfflineAsset(url) ?: return null
        return runCatching {
            val stream = context.applicationContext.assets.open(assetPath)
            WebResourceResponse(
                "application/javascript",
                "UTF-8",
                200,
                "OK",
                mapOf(
                    "Access-Control-Allow-Origin" to "*",
                    "Cache-Control" to "public, max-age=86400",
                    "X-Content-Type-Options" to "nosniff",
                    "X-Nexo-Offline-Lib" to assetPath,
                ),
                stream,
            )
        }.getOrNull()
    }
}
