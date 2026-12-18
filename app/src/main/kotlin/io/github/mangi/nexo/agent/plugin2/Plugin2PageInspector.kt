package io.github.mangi.nexo.agent.plugin2

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.github.mangi.nexo.agent.accessibility.MainThreadCallGate
import io.github.mangi.nexo.agent.artifact.ArtifactBusEndpointBridges
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.media.encodeAgentScreenPng
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.tool.ToolPreconditionException
import io.github.mangi.nexo.data.model.AppearanceThemeMode
import io.github.mangi.nexo.data.repository.AppearanceSettingsRepository
import io.github.zhh_lgtm.nexo.kernel.api.PluginThemeTokens
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

internal object Plugin2PageAssetServer {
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

    fun mimeTypeForName(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "html", "htm" -> "text/html"
        "js", "mjs", "cjs" -> "application/javascript"
        "css" -> "text/css"
        "json" -> "application/json"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "ico" -> "image/x-icon"
        "woff" -> "font/woff"
        "woff2" -> "font/woff2"
        "ttf" -> "font/ttf"
        "otf" -> "font/otf"
        "csv" -> "text/csv"
        "txt", "md" -> "text/plain"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "mp4" -> "video/mp4"
        else -> "application/octet-stream"
    }
}

internal data class Plugin2InspectTarget(
    val pluginId: String,
    val rootDir: File,
    val pagePath: String,
    val spaFallback: Boolean,
    val fallbackEntry: String,
    val previewMode: String,
    val record: Plugin2Record?,
    val safeMode: Boolean,
    val manifest: Plugin2Manifest? = record?.manifest,
)

internal object Plugin2InspectPolicy {
    fun resolveTarget(
        store: Plugin2Store,
        pluginId: String,
        rawPath: String,
        requestedPage: String,
    ): Plugin2InspectTarget {
        val safeMode = store.isSafeMode()
        val record = pluginId.takeIf(String::isNotBlank)?.let(store::findRecord)
        val rootDir: File
        val manifest: Plugin2Manifest?
        val previewMode: String
        if (rawPath.isNotBlank()) {
            val direct = File(rawPath)
            val underDev = File(store.devRoot, rawPath)
            val resolvedDir = when {
                direct.isDirectory -> direct
                underDev.isDirectory -> underDev
                else -> throw ToolPreconditionException("PLUGIN2_DIR_NOT_FOUND", "找不到插件目录：$rawPath")
            }
            val report = Plugin2Validator.validateDirectory(resolvedDir, store.devRoot)
            manifest = report.manifest
            rootDir = resolvedDir.canonicalFile
            previewMode = "draft_readonly"
        } else if (record != null) {
            rootDir = File(record.installDir).canonicalFile
            manifest = record.manifest
            previewMode = if (record.isOperational(safeMode)) "installed_readonly" else "installed_unapproved_readonly"
        } else if (pluginId.isNotBlank()) {
            val draftDir = File(store.devRoot, pluginId.replace(Regex("[^A-Za-z0-9._-]"), "_"))
            if (!draftDir.isDirectory) {
                throw ToolPreconditionException("PLUGIN2_NOT_FOUND", "未安装且未找到开发目录：$pluginId")
            }
            val report = Plugin2Validator.validateDirectory(draftDir, store.devRoot)
            manifest = report.manifest
            rootDir = draftDir.canonicalFile
            previewMode = "draft_readonly"
        } else {
            throw IllegalArgumentException("inspect 需要提供 plugin_id 或 path")
        }

        val entryPage = requestedPage.trim().trimStart('/').ifBlank {
            manifest?.primaryEntryPage() ?: "pages/index.html"
        }
        if (entryPage.contains("..") || entryPage.contains('\\') || entryPage.any(Char::isISOControl)) {
            throw ToolPreconditionException("INVALID_ARGUMENT", "page_path 非法：$entryPage")
        }
        val targetFile = File(rootDir, entryPage).canonicalFile
        if (targetFile == rootDir || !targetFile.toPath().startsWith(rootDir.toPath()) || !targetFile.isFile) {
            throw ToolPreconditionException("PLUGIN2_PAGE_NOT_FOUND", "找不到插件页面：$entryPage")
        }
        return Plugin2InspectTarget(
            pluginId = manifest?.id ?: pluginId.ifBlank { rootDir.name },
            rootDir = rootDir,
            pagePath = entryPage,
            spaFallback = manifest?.miniApp?.spaFallback == true,
            fallbackEntry = manifest?.miniApp?.entry ?: entryPage,
            previewMode = previewMode,
            record = record,
            safeMode = safeMode,
            manifest = manifest,
        )
    }

    /**
     * Strictly read-only inspect-mode bridge handler so Mini Apps calling `nexo.app.info()`,
     * `nexo.storage.get()`, `nexo.db.query()`, `nexo.preferences.get()` on boot can render their
     * UI cleanly during `plugin inspect` without any state mutations or external side effects.
     */
    fun handleReadOnlyBridgeRequest(
        target: Plugin2InspectTarget,
        manager: Plugin2RuntimeManager,
        themeTokens: PluginThemeTokens,
        origin: String,
        request: Plugin2PageRequest,
    ): JSONObject {
        val manifest = target.manifest
        val params = request.params
        val result: Any? = when (request.method) {
            "app.info" -> JSONObject()
                .put("id", target.pluginId)
                .put("name", manifest?.name?.resolve() ?: target.pluginId)
                .put("version", manifest?.version ?: "1.0.0")
                .put("appType", manifest?.appType ?: "mini_app")
                .put("displayMode", manifest?.miniApp?.displayMode ?: "immersive")
                .put("category", manifest?.miniApp?.category.orEmpty())
                .put("schemaVersion", manifest?.miniApp?.schemaVersion ?: 1)
                .put("dbBytes", 0)
                .put("kvCount", 0)
                .put("inspectMode", true)
                .put("allowedDomains", JSONArray(manifest?.network?.allowedDomains.orEmpty()))
                .put("permissions", JSONArray(manifest?.declaredPermissions().orEmpty()))
            "ui.getContext" -> JSONObject()
                .put("pluginId", target.pluginId)
                .put("version", manifest?.version ?: "1.0.0")
                .put("name", manifest?.name?.resolve() ?: target.pluginId)
                .put("dark", themeTokens.isDark)
                .put("skin", themeTokens.skin.wireValue)
                .put("displayMode", manifest?.miniApp?.displayMode ?: "immersive")
                .put("safeTop", if (manifest?.miniApp?.displayMode == "immersive") 48 else 0)
                .put("safeBottom", 0)
                .put("origin", origin)
                .put("inspectMode", true)
            "storage.get" -> {
                val key = params.optString("key")
                val value = target.record?.let { runCatching { manager.storageEngine.kvGet(it.id, key) }.getOrNull() }
                JSONObject().put("value", value ?: JSONObject.NULL)
            }
            "storage.keys" -> {
                val prefix = params.optString("prefix", "")
                val keys = target.record?.let { runCatching { manager.storageEngine.kvKeys(it.id, prefix) }.getOrNull() }
                    .orEmpty()
                JSONObject().put("keys", JSONArray(keys))
            }
            "db.query" -> {
                val sql = params.optString("sql").trim()
                val argsArr = params.optJSONArray("args") ?: JSONArray()
                val args = (0 until argsArr.length()).map { i -> if (argsArr.isNull(i)) "" else argsArr.opt(i).toString() }
                val rows = if (target.record != null && isReadOnlySql(sql)) {
                    runCatching { manager.storageEngine.dbQuery(target.record.id, sql, args) }.getOrNull() ?: JSONArray()
                } else JSONArray()
                JSONObject().put("rows", rows)
            }
            "db.schemaVersion" -> {
                val ver = target.record?.let { runCatching { manager.storageEngine.dbSchemaVersion(it.id) }.getOrNull() }
                    ?: (manifest?.miniApp?.schemaVersion ?: 1)
                JSONObject().put("version", ver)
            }
            "db.migrate" -> JSONObject()
                .put("migrated", false)
                .put("version", manifest?.miniApp?.schemaVersion ?: 1)
                .put("inspectReadOnly", true)
            "preferences.all" -> buildInspectPreferences(target, manager)
            "preferences.get" -> buildInspectPreferences(target, manager).opt(params.optString("key")) ?: JSONObject.NULL
            "permissions.list" -> {
                val arr = JSONArray()
                target.record?.let { rec ->
                    manager.permissionStore.listStates(rec).forEach { st ->
                        arr.put(
                            JSONObject()
                                .put("capability", st.capability)
                                .put("label", st.label)
                                .put("granted", st.granted),
                        )
                    }
                }
                JSONObject().put("permissions", arr)
            }
            "permissions.check" -> {
                val cap = params.optString("capability").trim()
                val declared = manifest?.declaredPermissions()?.contains(cap) == true
                val granted = target.record?.let { manager.permissionStore.isGranted(it, cap) } ?: false
                JSONObject().put("capability", cap).put("declared", declared).put("granted", granted)
                    .put("available", false).put("reason", "PLUGIN2_INSPECT_READONLY")
            }
            "fs.read" -> JSONObject().put("content", "").put("exists", false)
            "fs.exists" -> false
            "fs.list" -> JSONArray()
            "models.list" -> JSONObject().put("available", false).put("models", JSONArray())
            "tools.list" -> JSONObject().put("tools", JSONArray())
            "log", "ui.toast", "ui.setResult" -> JSONObject().put("ok", true)
            else -> return JSONObject()
                .put("id", request.id)
                .put("ok", false)
                .put("code", "PLUGIN2_INSPECT_READONLY")
                .put("error", "PLUGIN2_INSPECT_READONLY:${request.method}")
        }
        val payloadJson = when (result) {
            is JSONObject -> result.toString()
            is JSONArray -> result.toString()
            null, JSONObject.NULL -> "null"
            is Boolean, is Number -> result.toString()
            else -> JSONObject.quote(result.toString())
        }
        return JSONObject()
            .put("id", request.id)
            .put("ok", true)
            .put("payloadJson", payloadJson)
    }

    private fun isReadOnlySql(sql: String): Boolean {
        val head = sql.trimStart().lowercase()
        return head.startsWith("select ") || head.startsWith("with ") || head.startsWith("pragma ") || head.startsWith("explain ")
    }

    private fun buildInspectPreferences(target: Plugin2InspectTarget, manager: Plugin2RuntimeManager): JSONObject {
        val manifest = target.manifest ?: return JSONObject()
        if (target.record != null) {
            return runCatching { manager.store.preferences().getAll(target.record.id, manifest) }
                .getOrElse { JSONObject() }
        }
        val defaults = JSONObject()
        manifest.contributes.preferences.forEach { pref ->
            if (pref.type != "password" && pref.defaultValue != null) {
                defaults.put(pref.key, pref.defaultValue)
            }
        }
        return defaults
    }

    fun errorCollectorBootstrapScript(): String = """
        (function() {
          if (window.__nexoInspectErrorsInstalled) return;
          window.__nexoInspectErrorsInstalled = true;
          window.__nexoInspectErrors = window.__nexoInspectErrors || [];
          window.addEventListener('error', function(ev) {
            try {
              if (window.__nexoInspectErrors.length < 24) {
                window.__nexoInspectErrors.push({
                  level: 'ERROR',
                  source: String((ev && ev.filename) || 'window.onerror').slice(0, 160),
                  line: Number((ev && ev.lineno) || 0),
                  message: String((ev && ev.message) || 'Uncaught error').slice(0, 400)
                });
              }
            } catch (_) {}
          });
          window.addEventListener('unhandledrejection', function(ev) {
            try {
              if (window.__nexoInspectErrors.length < 24) {
                var r = ev && ev.reason;
                window.__nexoInspectErrors.push({
                  level: 'ERROR',
                  source: 'unhandledrejection',
                  line: 0,
                  message: String((r && r.message) || r || 'Unhandled promise rejection').slice(0, 400)
                });
              }
            } catch (_) {}
          });
        })();
    """.trimIndent()

    fun domSummaryScript(): String = """
        (function() {
          try {
            var docEl = document.documentElement;
            var body = document.body;
            var text = (body ? (body.innerText || body.textContent || '') : '')
              .replace(/\s+/g, ' ').trim();
            var interactive = document.querySelectorAll('button,a[href],input,select,textarea,[role="button"]');
            var samples = [];
            for (var i = 0; i < interactive.length && samples.length < 15; i++) {
              var el = interactive[i];
              var label = (el.innerText || el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.tagName).replace(/\s+/g, ' ').trim().slice(0, 60);
              if (label) samples.push(el.tagName.toLowerCase() + ':' + label);
            }
            var scrollW = Math.max(body ? body.scrollWidth : 0, docEl ? docEl.scrollWidth : 0);
            var clientW = docEl ? docEl.clientWidth : window.innerWidth;
            var scrollH = Math.max(body ? body.scrollHeight : 0, docEl ? docEl.scrollHeight : 0);
            return JSON.stringify({
              title: String(document.title || '').slice(0, 120),
              ready_state: String(document.readyState || ''),
              text_length: text.length,
              text_preview: text.slice(0, 1200),
              interactive_count: interactive.length,
              interactive_samples: samples,
              viewport_width: clientW,
              viewport_height: docEl ? docEl.clientHeight : window.innerHeight,
              content_width: scrollW,
              content_height: scrollH,
              horizontal_overflow: scrollW > clientW + 2,
              empty_body: text.length === 0 && (!body || body.children.length === 0),
              runtime_errors: Array.isArray(window.__nexoInspectErrors) ? window.__nexoInspectErrors : []
            });
          } catch (e) {
            return JSON.stringify({ dom_error: String(e && e.message || e) });
          }
        })()
    """.trimIndent()
}

internal object Plugin2PageInspector {
    private val mainHandler = Handler(Looper.getMainLooper())
    private const val MAX_CONSOLE_ENTRIES = 40
    private const val LOAD_TIMEOUT_MS = 12_000L

    @SuppressLint("SetJavaScriptEnabled")
    fun inspect(context: Context, args: JSONObject): AgentToolProtocol.ToolResult {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw ToolPreconditionException("MAIN_THREAD_CALL", "plugin inspect 不能阻塞主线程")
        }
        val appContext = context.applicationContext
        val manager = Plugin2RuntimeManager.get(appContext)
        val target = Plugin2InspectPolicy.resolveTarget(
            store = manager.store,
            pluginId = args.optString("plugin_id").trim(),
            rawPath = args.optString("path").trim(),
            requestedPage = args.optString("page_path").trim(),
        )
        val waitMs = args.optLong("wait_ms", 450L).coerceIn(0L, 5_000L)
        val readImage = args.optBoolean("read_image", true)

        val safeFolder = target.pluginId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val isolatedOrigin = Plugin2PageBridgePolicy.originForApp(target.pluginId)
        val pagePolicy = Plugin2PageBridgePolicy(safeFolder, isolatedOrigin)
        val startUrl = pagePolicy.pageUrl(target.pagePath)

        val consoleLogs = mutableListOf<JSONObject>()
        val resourceErrors = mutableListOf<String>()
        val loadLatch = CountDownLatch(1)
        var mainFrameLoadError: String? = null
        var webView: WebView? = null

        val inspectThemeTokens = resolveInspectThemeTokens(appContext)
        val safeTopPx = if (target.manifest?.miniApp?.displayMode == "immersive") 48 else 0
        val accentHex = target.manifest?.miniApp?.accentColor
        val defaultCssVars = PluginThemeCssInjector.renderRootCss(
            tokens = inspectThemeTokens,
            safeTopPx = safeTopPx,
            safeBottomPx = 0,
            accentHex = accentHex,
        )
        val inspectBgColor = runCatching { Color.parseColor(inspectThemeTokens.bgHex) }.getOrDefault(Color.WHITE)

        try {
            callOnMain {
                runCatching { WebView.enableSlowWholeDocumentDraw() }
                val view = WebView(appContext).apply {
                    setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    setBackgroundColor(inspectBgColor)
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        allowFileAccess = false
                        allowContentAccess = false
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        mediaPlaybackRequiresUserGesture = true
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    }
                    // Lightweight read-only inspect bridge so boot-time `app.info`/`storage.get`/`db.query`/`preferences.get`
                    // succeed without mutating host or plugin state.
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                        runCatching {
                            WebViewCompat.addWebMessageListener(
                                this,
                                "__NexoAndroidBridge",
                                setOf(pagePolicy.origin),
                            ) { senderView, message, origin, mainFrame, replyProxy ->
                                if (!pagePolicy.acceptsSender(origin.toString(), mainFrame, senderView.url)) {
                                    return@addWebMessageListener
                                }
                                val raw = runCatching { message.data }.getOrNull() ?: return@addWebMessageListener
                                val req = Plugin2PageRequest.parse(raw) ?: return@addWebMessageListener
                                val reply = Plugin2InspectPolicy.handleReadOnlyBridgeRequest(
                                    target = target,
                                    manager = manager,
                                    themeTokens = inspectThemeTokens,
                                    origin = pagePolicy.origin,
                                    request = req,
                                )
                                runCatching { replyProxy.postMessage(reply.toString()) }
                            }
                        }
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                            if (consoleMessage == null) return false
                            synchronized(consoleLogs) {
                                if (consoleLogs.size < MAX_CONSOLE_ENTRIES) {
                                    consoleLogs.add(
                                        JSONObject()
                                            .put("level", consoleMessage.messageLevel().name)
                                            .put("message", consoleMessage.message().orEmpty().take(400))
                                            .put("source", consoleMessage.sourceId()?.let(pagePolicy::pluginFile) ?: "")
                                            .put("line", consoleMessage.lineNumber()),
                                    )
                                }
                            }
                            return true
                        }
                    }
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                            !request.isForMainFrame || pagePolicy.pluginFile(request.url.toString()) == null

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): WebResourceResponse {
                            val url = request?.url?.toString()
                                ?: return Plugin2PageAssetServer.blockedPageRequest(Plugin2PageAssetServer.RequestFailure.INVALID_REQUEST)
                            if (request.method != "GET") {
                                return Plugin2PageAssetServer.blockedPageRequest(Plugin2PageAssetServer.RequestFailure.METHOD_NOT_ALLOWED)
                            }
                            if (!request.isForMainFrame) {
                                pagePolicy.sdkAsset(url)?.let { name ->
                                    return Plugin2PageAssetServer.serveSdkAsset(appContext, name, defaultCssVars)
                                        ?: Plugin2PageAssetServer.blockedPageRequest(Plugin2PageAssetServer.RequestFailure.RESOURCE_UNAVAILABLE)
                                }
                            }
                            val relativePath = pagePolicy.pluginFile(url)
                            if (relativePath == null) {
                                return Plugin2PageNetworkProxy.proxySubresource(
                                    record = target.record,
                                    permissions = manager.permissionStore,
                                    rawUrl = url,
                                    isForMainFrame = request.isForMainFrame,
                                    method = request.method.orEmpty(),
                                    isolatedOrigin = pagePolicy.origin,
                                    requestHeaders = request.requestHeaders.orEmpty(),
                                )
                            }
                            return runCatching {
                                var file = File(target.rootDir, relativePath).canonicalFile
                                if ((!file.isFile || file == target.rootDir) &&
                                    target.spaFallback &&
                                    request.isForMainFrame &&
                                    !relativePath.substringAfterLast('/').contains('.')
                                ) {
                                    file = File(target.rootDir, target.fallbackEntry).canonicalFile
                                }
                                if (file == target.rootDir || !file.toPath().startsWith(target.rootDir.toPath())) {
                                    return Plugin2PageAssetServer.blockedPageRequest(Plugin2PageAssetServer.RequestFailure.RESOURCE_NOT_ALLOWED)
                                }
                                val allowedOrigins = Plugin2PageAssetServer.allowedOriginsForRecord(
                                    target.record,
                                    manager.permissionStore,
                                )
                                Plugin2PageAssetServer.servePluginFile(file, allowedOrigins)
                            }.getOrElse { Plugin2PageAssetServer.blockedPageRequest(Plugin2PageAssetServer.RequestFailure.RESOURCE_UNAVAILABLE) }
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            view?.evaluateJavascript(Plugin2InspectPolicy.errorCollectorBootstrapScript(), null)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            view?.evaluateJavascript(
                                PluginThemeCssInjector.liveUpdateScript(
                                    tokens = inspectThemeTokens,
                                    safeTopPx = safeTopPx,
                                    safeBottomPx = 0,
                                    accentHex = accentHex,
                                ),
                                null,
                            )
                            view?.evaluateJavascript(Plugin2InspectPolicy.errorCollectorBootstrapScript(), null)
                            loadLatch.countDown()
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?,
                        ) {
                            val desc = Plugin2PageAssetServer.resourceLoadDiagnostic(error?.errorCode, request?.url?.host)
                            synchronized(resourceErrors) {
                                if (resourceErrors.size < 20) resourceErrors.add(desc.take(240))
                            }
                            if (request?.isForMainFrame == true) {
                                mainFrameLoadError = desc
                                loadLatch.countDown()
                            }
                        }

                        override fun onReceivedHttpError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            errorResponse: WebResourceResponse?,
                        ) {
                            val code = errorResponse?.responseHeaders?.get(Plugin2PageAssetServer.ERROR_CODE_HEADER)
                            val desc = "HTTP ${errorResponse?.statusCode ?: 0} ${code.orEmpty()}: ${request?.url?.host.orEmpty()}"
                            synchronized(resourceErrors) {
                                if (resourceErrors.size < 20) resourceErrors.add(desc.take(240))
                            }
                        }
                    }
                }
                val metrics = appContext.resources.displayMetrics
                val width = metrics.widthPixels.coerceIn(720, 1_080)
                val height = metrics.heightPixels.coerceIn(1_280, 2_160)
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
                )
                view.layout(0, 0, width, height)
                webView = view
                view.loadUrl(startUrl)
            }

            val loaded = loadLatch.await(LOAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (loaded && waitMs > 0) Thread.sleep(waitMs)
            if (loaded) awaitLayoutPaintFrames(requireNotNull(webView))

            val domJson = evaluateDomSummary(requireNotNull(webView))
            val image = if (readImage) capturePng(requireNotNull(webView), inspectBgColor) else null
            val errorLogs = JSONArray()
            val allLogs = JSONArray()
            synchronized(consoleLogs) {
                consoleLogs.forEach { entry ->
                    allLogs.put(entry)
                    if (entry.optString("level") == "ERROR") errorLogs.put(entry)
                }
            }
            val runtimeErrors = domJson.optJSONArray("runtime_errors")
            if (runtimeErrors != null) {
                for (i in 0 until runtimeErrors.length()) {
                    runtimeErrors.optJSONObject(i)?.let { errObj ->
                        errorLogs.put(errObj)
                        allLogs.put(errObj)
                    }
                }
            }
            val artifactHandle = ArtifactBusEndpointBridges.registerPluginPage(
                bus = NexoArtifactBus.shared,
                pluginId = target.pluginId,
                pageRoute = target.pagePath,
                title = domJson.optString("title").ifBlank { "${target.pluginId}:${target.pagePath}" },
                runId = RuntimeInvocationScope.controller?.executionIdentity?.runId?.value,
            )
            val payload = JSONObject()
                .put("ok", mainFrameLoadError == null)
                .put("plugin_id", target.pluginId)
                .put("page_path", target.pagePath)
                .put("artifact_handle_id", artifactHandle.id)
                .put("preview_mode", target.previewMode)
                .put("loaded", loaded)
                .put("main_frame_error", mainFrameLoadError ?: JSONObject.NULL)
                .put("dom", domJson)
                .put("console_error_count", errorLogs.length())
                .put("console_errors", errorLogs)
                .put("console_logs", allLogs)
                .put("resource_errors", JSONArray(synchronized(resourceErrors) { resourceErrors.toList() }))
            target.record?.let { rec ->
                payload.put("enabled", rec.enabled)
                    .put("approved", rec.approved)
                    .put("operational", rec.isOperational(target.safeMode))
            }
            if (image != null) {
                payload.put("image_width", image.width)
                    .put("image_height", image.height)
                    .put("image_bytes", image.bytes)
            }
            return AgentToolProtocol.ToolResult(
                content = payload.toString(2),
                images = listOfNotNull(image),
            )
        } finally {
            webView?.let { view ->
                mainHandler.post {
                    runCatching { view.stopLoading() }
                    runCatching { view.destroy() }
                }
            }
        }
    }

    private fun evaluateDomSummary(view: WebView): JSONObject {
        val future = CompletableFuture<String>()
        mainHandler.post {
            runCatching {
                view.evaluateJavascript(Plugin2InspectPolicy.domSummaryScript()) { raw ->
                    future.complete(raw ?: "{}")
                }
            }.onFailure { future.complete("{}") }
        }
        val raw = runCatching { future.get(4_000L, TimeUnit.MILLISECONDS) }.getOrDefault("{}")
        val decoded = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull() ?: raw
        return runCatching { JSONObject(decoded) }.getOrElse { JSONObject() }
    }

    private fun awaitLayoutPaintFrames(view: WebView) {
        val painted = CountDownLatch(1)
        mainHandler.post {
            runCatching {
                view.invalidate()
                view.evaluateJavascript(
                    "(function(){requestAnimationFrame(function(){requestAnimationFrame(function(){});});return 1;})();",
                ) {
                    mainHandler.postDelayed({ painted.countDown() }, 80L)
                }
            }.onFailure { painted.countDown() }
        }
        runCatching { painted.await(1_000L, TimeUnit.MILLISECONDS) }
    }

    private fun capturePng(view: WebView, backgroundColor: Int = Color.WHITE): AgentToolProtocol.ModelImage? {
        val bitmap = callOnMain {
            val w = view.width.coerceAtLeast(1)
            val h = view.height.coerceAtLeast(1)
            val scale = minOf(1f, 720f / w, 1_440f / h)
            val outW = (w * scale).roundToInt().coerceAtLeast(1)
            val outH = (h * scale).roundToInt().coerceAtLeast(1)
            view.invalidate()
            val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            try {
                Canvas(bmp).also { canvas ->
                    canvas.drawColor(backgroundColor)
                    canvas.scale(scale, scale)
                    view.draw(canvas)
                }
                bmp
            } catch (t: Throwable) {
                bmp.recycle()
                throw t
            }
        }
        return try {
            val bytes = encodeAgentScreenPng(bitmap)
            AgentToolProtocol.ModelImage(
                reference = "data:image/png;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP),
                mimeType = "image/png",
                bytes = bytes.size,
                width = bitmap.width,
                height = bitmap.height,
                source = "plugin_inspect",
                preserveOriginal = true,
            )
        } finally {
            bitmap.recycle()
        }
    }

    private fun <T> callOnMain(timeoutMs: Long = 10_000L, block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val future = CompletableFuture<T>()
        val gate = MainThreadCallGate()
        val action = Runnable {
            if (gate.tryStart()) {
                try { future.complete(block()) }
                catch (failure: Throwable) { future.completeExceptionally(failure) }
                finally { gate.finish() }
            }
        }
        check(mainHandler.post(action)) { "主线程不可用" }
        return future.get(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun resolveInspectThemeTokens(appContext: Context): PluginThemeTokens {
        val snapshot = AppearanceSettingsRepository.startupSnapshot()
        val systemDark = (appContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val isDark = when (snapshot?.themeMode) {
            AppearanceThemeMode.DARK -> true
            AppearanceThemeMode.LIGHT -> false
            else -> systemDark
        }
        return if (snapshot?.skin?.isGlass == true) {
            PluginThemeTokens.defaultLiquidGlass(isDark = isDark)
        } else {
            PluginThemeTokens.defaultClassic(isDark = isDark)
        }
    }
}
