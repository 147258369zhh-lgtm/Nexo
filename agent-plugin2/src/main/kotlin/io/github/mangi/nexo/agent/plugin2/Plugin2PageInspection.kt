package io.github.mangi.nexo.agent.plugin2

import android.annotation.SuppressLint
import android.content.Context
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
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.mangi.nexo.agent.tool.ToolPreconditionException
import io.github.zhh_lgtm.nexo.kernel.api.PluginThemeTokens
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class Plugin2PageInspection(
    private val sources: (Context) -> Plugin2InspectionSources,
    private val resolveInspectThemeTokens: (Context) -> PluginThemeTokens,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val MAX_CONSOLE_ENTRIES = 40
    private val LOAD_TIMEOUT_MS = 12_000L

    @SuppressLint("SetJavaScriptEnabled")
    fun inspect(context: Context, args: JSONObject): AgentToolProtocol.ToolResult {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw ToolPreconditionException("MAIN_THREAD_CALL", "plugin inspect 不能阻塞主线程")
        }
        val appContext = context.applicationContext
        val manager = sources(appContext)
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
                        ): WebResourceResponse = interceptPluginPageRequest(
                            appContext, target, manager.permissionStore, pagePolicy, request, defaultCssVars,
                        )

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
                runId = RunExecutionScope.current()?.executionIdentity?.runId?.value,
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
}
