package io.github.mangi.nexo.ui.screens.artwork

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import io.github.mangi.nexo.data.repository.ChatArtifactVersions
import io.github.mangi.nexo.data.repository.VerifiedArtifactFiles
import io.github.mangi.nexo.ui.components.artworkHtml
import io.github.mangi.nexo.ui.components.classifyRichCodeBlock
import io.github.zhh_lgtm.nexo.ui.chat.ArtifactCanvasSurface
import io.github.zhh_lgtm.nexo.ui.chat.ArtifactSelection
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.repository.AppearanceSettingsRepository
import io.github.mangi.nexo.ui.app.AgentAppTheme
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.OfflineWebLibInterceptor
import io.github.mangi.nexo.ui.screens.browser.AgentBrowserActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLConnection

/** Runs in :artwork, with a distinct WebView profile and no bridge to Agent/browser credentials. */
open class NexoWebArtworkActivity : ComponentActivity() {
    private var webView: WebView? = null
    private var link by mutableStateOf<String?>(null)
    private var pageError by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!profileSet) {
            WebView.setDataDirectorySuffix("nexo_artwork")
            profileSet = true
        }
        enableEdgeToEdge()
        val appearance = runCatching { Json.decodeFromString(AppearanceSettings.serializer(), intent.getStringExtra("appearance") ?: "{}") }
            .getOrDefault(AppearanceSettings())
        lifecycleScope.launch {
            val bundle = withContext(Dispatchers.IO) { NexoWebArtworkStore.load(this@NexoWebArtworkActivity, intent.getStringExtra("bundle").orEmpty()) }
            setContent {
                AgentAppTheme(appearance, applyInterfaceScale = true) {
                    if (bundle != null) Artwork(bundle) else Column(
                        Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp),
                        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("作品不可读取，请从消息重新打开")
                        NexoCompactAction(text = "返回", onClick = { finish() })
                    }
                }
            }
        }
    }

    @Composable
    private fun Artwork(initial: NexoWebArtworkBundle) {
        var bundle by remember { mutableStateOf(initial) }
        var active by remember { mutableStateOf(intent.getStringExtra("sourceArtifact")) }
        val versions by produceState(emptyList<String>(), initial.id) {
            val id = active ?: return@produceState
            try { value = withContext(Dispatchers.IO) { ChatArtifactVersions.siblings(this@NexoWebArtworkActivity, id) } }
            catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; toast("版本记录不可用") }
        }
        val colors = io.github.mangi.nexo.ui.components.artworkPalette()
        var showSource by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        val source by produceState("", bundle.id) {
            value = withContext(Dispatchers.IO) { bundle.source.readText(Charsets.UTF_8).let { if (it.length > 96_000) it.take(96_000) + "\n\n… 完整源码可通过保存作品查看" else it } }
        }
        val savePng = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { destination ->
            val currentView = webView
            if (destination != null && currentView != null && currentView.width > 0 && currentView.height > 0) {
                busy = true
                val position = IntArray(2).also(currentView::getLocationInWindow)
                val w = currentView.width.coerceAtMost(2160)
                val h = currentView.height.coerceAtMost(3840)
                val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                try {
                    PixelCopy.request(
                        window,
                        Rect(position[0], position[1], position[0] + currentView.width, position[1] + currentView.height),
                        bitmap,
                        { result ->
                            if (result == PixelCopy.SUCCESS) {
                                lifecycleScope.launch(Dispatchers.IO) {
                                    val saved = runCatching {
                                        contentResolver.openOutputStream(destination)?.use { out ->
                                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                                        } ?: error("无法打开输出文件")
                                    }.isSuccess
                                    bitmap.recycle()
                                    withContext(Dispatchers.Main) {
                                        busy = false
                                        toast(if (saved) "PNG 截图已保存" else "截图保存失败")
                                    }
                                }
                            } else {
                                bitmap.recycle()
                                busy = false
                                toast("截图捕获失败")
                            }
                        },
                        Handler(Looper.getMainLooper()),
                    )
                } catch (_: Exception) {
                    bitmap.recycle()
                    busy = false
                    toast("截图捕获失败")
                }
            }
        }
        val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { destination ->
            if (destination != null) lifecycleScope.launch {
                busy = true
                try {
                    io.github.mangi.nexo.data.repository.WebArtworkExport.save(this@NexoWebArtworkActivity,
                        bundle.id, active, destination) { NexoWebArtworkStore.export(bundle, it) }
                    toast("作品已保存，包含本地依赖资源")
                }
                catch (failure: Exception) { if (failure is kotlinx.coroutines.CancellationException) throw failure; toast("作品保存失败") }
                finally { busy = false }
            }
        }
        BackHandler { if (showSource) showSource = false else finish() }
        SideEffect { webView?.apply { visibility = if (showSource) View.INVISIBLE else View.VISIBLE; if (showSource) pauseTimers() else resumeTimers() } }
        val selection = active?.let { id ->
            ArtifactSelection(versions, id) { next ->
                if (!busy && next != id) lifecycleScope.launch {
                    busy = true
                    try {
                        val updated = prepareVersion(this@NexoWebArtworkActivity, next, colors)
                        pageError = null
                        link = null
                        bundle = updated
                        active = next
                        intent.putExtra("sourceArtifact", next).putExtra("bundle", updated.id)
                    } catch (failure: Exception) {
                        if (failure is kotlinx.coroutines.CancellationException) throw failure
                        toast("该版本已不可读取")
                    } finally { busy = false }
                }
            }
        }
        ArtifactCanvasSurface(bundle.title, { finish() }, selection, actions = {
                NexoCompactAction(text = if (showSource) "预览" else "源码", onClick = { showSource = !showSource })
                NexoCompactAction(text = "", icon = NexoIcons.PhotoCamera, modifier = Modifier.semantics { contentDescription = "保存PNG截图" }, enabled = !busy && !showSource, onClick = { savePng.launch("Nexo-截图-${bundle.id.take(10)}.png") })
                NexoCompactAction(text = "", icon = NexoIcons.Download, modifier = Modifier.semantics { contentDescription = "保存完整作品" }, enabled = !busy, onClick = { save.launch("Nexo-作品-${bundle.id.take(10)}.zip") })
                NexoCompactAction(text = "", icon = NexoIcons.Share, modifier = Modifier.semantics { contentDescription = "分享作品" }, enabled = !busy, onClick = {
                    lifecycleScope.launch {
                        busy = true
                        try {
                            val file = withContext(Dispatchers.IO) {
                                val directory = File(cacheDir, "workspace-share").apply { check(isDirectory || mkdirs()) }
                                File(directory, "Nexo-作品-${bundle.id.take(10)}.zip").also { NexoWebArtworkStore.export(bundle, it.outputStream()) }
                            }
                            val uri = FileProvider.getUriForFile(this@NexoWebArtworkActivity, "$packageName.files", file)
                            val intent = Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, uri)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = android.content.ClipData.newRawUri(bundle.title, uri) }
                            startActivity(Intent.createChooser(intent, "分享作品"))
                        } catch (failure: Exception) { if (failure is kotlinx.coroutines.CancellationException) throw failure; toast("作品分享失败") }
                        finally { busy = false }
                    }
                })
        }) {
            pageError?.let { message -> Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(message, Modifier.weight(1f), color = MiuixTheme.colorScheme.error, style = MiuixTheme.textStyles.footnote1)
                NexoCompactAction(text = "重试", onClick = { recreate() })
            } }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                key(bundle.id) {
                    AndroidView(factory = { createWebView(bundle) }, modifier = Modifier.fillMaxSize(), onRelease = { view ->
                        if (view === webView) webView = null
                        view.stopLoading()
                        view.destroy()
                    })
                }
                if (showSource) SelectionContainer { Text(source, Modifier.fillMaxSize().background(MiuixTheme.colorScheme.surface).verticalScroll(rememberScrollState()).padding(16.dp),
                    style = MiuixTheme.textStyles.body2.copy(fontFamily = FontFamily.Monospace)) }
            }
        }
        link?.let { url -> WindowDialog(show = true, title = "打开网页", summary = url, onDismissRequest = { link = null }) {
            MiuixDialogActions(confirmText = "内置浏览器打开", onCancel = { link = null }, onConfirm = {
                link = null
                startActivity(AgentBrowserActivity.createIntent(this@NexoWebArtworkActivity, "artwork-links", url))
            })
        } }
    }

    private fun createWebView(bundle: NexoWebArtworkBundle): WebView {
        val host = bundle.webOriginHost
        return WebView(this).apply {
            webView = this
            isLongClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
            setOnLongClickListener { false }
            resumeTimers()
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
                mediaPlaybackRequiresUserGesture = true
                safeBrowsingEnabled = true
            }
            CookieManager.getInstance().setAcceptCookie(false)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) { request.deny() }
                override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: android.webkit.GeolocationPermissions.Callback?) { callback?.invoke(origin, false, false) }
                override fun onShowFileChooser(view: WebView?, callback: android.webkit.ValueCallback<Array<android.net.Uri>>?, params: FileChooserParams?): Boolean { callback?.onReceiveValue(null); return true }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val uri = request.url
                    if (uri.scheme == "https" && uri.host == host) return false
                    if (request.isForMainFrame && request.hasGesture() && uri.scheme in setOf("https", "http")) link = uri.toString()
                    return true
                }
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val uri = request.url
                    if (uri.scheme == "https" && uri.host == host) {
                        return runCatching {
                        val path = uri.path?.removePrefix("/").orEmpty()
                        if (path.isBlank() || path.any(Char::isISOControl) || '\\' in path || path.split('/').any { it == ".." || it == "." } || path in setOf("bundle.json", "preview.png")) return denied()
                        val file = File(bundle.root, path).canonicalFile
                        if (!file.toPath().startsWith(bundle.root.canonicalFile.toPath()) || !file.isFile) return denied()
                        val mime = when (file.extension.lowercase()) { "html", "htm" -> "text/html"; "svg" -> "image/svg+xml"; "css" -> "text/css"; "js", "mjs" -> "application/javascript"; "json" -> "application/json"; else -> URLConnection.guessContentTypeFromName(file.name) ?: "application/octet-stream" }
                        WebResourceResponse(mime, "UTF-8", 200, "OK", mapOf(
                            "Content-Security-Policy" to "default-src 'self' https: data: blob:; script-src 'self' 'unsafe-inline' 'unsafe-eval' https: blob:; style-src 'self' 'unsafe-inline' https:; connect-src https:; frame-src 'none'; object-src 'none'; base-uri 'self'; form-action 'none'",
                            "Permissions-Policy" to "camera=(), microphone=(), geolocation=(), payment=()",
                            "X-Content-Type-Options" to "nosniff",
                        ), file.inputStream())
                        }.getOrElse { denied() }
                    }
                    OfflineWebLibInterceptor.interceptIfBundled(this@NexoWebArtworkActivity, request)?.let { return it }
                    return if (uri.scheme in setOf("https", "data", "blob")) null else denied()
                }
                override fun onPageFinished(view: WebView, url: String) { view.postDelayed({ capture(view, bundle) }, 900) }
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) { if (request.isForMainFrame) pageError = "作品暂时无法显示，可查看源码或重试" }
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    (view.parent as? android.view.ViewGroup)?.removeView(view)
                    view.destroy(); webView = null; pageError = "网页渲染已停止，作品文件仍然保留"
                    return true
                }
            }
            loadUrl("https://$host/${bundle.entry}")
        }
    }

    private fun capture(view: WebView, bundle: NexoWebArtworkBundle) {
        if (isFinishing || isDestroyed || !view.isAttachedToWindow || view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) return
        val position = IntArray(2).also(view::getLocationInWindow)
        val height = minOf(view.height, view.width * 3 / 4)
        val width = minOf(view.width, 720)
        val bitmap = Bitmap.createBitmap(width, (height.toFloat() * width / view.width).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(window, Rect(position[0], position[1], position[0] + view.width, position[1] + height), bitmap, { result ->
                if (result == PixelCopy.SUCCESS) {
                    val job = lifecycleScope.launch(Dispatchers.IO) {
                        val temporary = File(bundle.root, "preview-${java.util.UUID.randomUUID()}.tmp")
                        try {
                            temporary.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                            java.nio.file.Files.move(temporary.toPath(), bundle.thumbnail.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                        } catch (failure: Exception) { if (failure is kotlinx.coroutines.CancellationException) throw failure }
                        finally { temporary.delete() }
                    }
                    job.invokeOnCompletion { bitmap.recycle() }
                }
                else bitmap.recycle()
            }, Handler(Looper.getMainLooper()))
        } catch (_: IllegalArgumentException) { bitmap.recycle() }
    }

    private fun denied() = WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
    private fun toast(text: String) = NexoNotice.show(this, text, NexoNotice.SHORT)
    override fun onResume() { super.onResume(); webView?.onResume(); webView?.resumeTimers() }
    override fun onPause() { webView?.onPause(); webView?.pauseTimers(); super.onPause() }
    override fun onDestroy() { webView?.stopLoading(); super.onDestroy() }

    companion object {
        private var profileSet = false
        suspend fun openSource(context: Context, source: String, language: String?) = open(context, NexoWebArtworkStore.prepareSource(context, source, language))
        suspend fun openArtifact(context: Context, artifactId: String) = open(context, NexoWebArtworkStore.prepareArtifact(context, artifactId), artifactId)
        internal suspend fun openArtifact(context: Context, artifactId: String, colors: io.github.mangi.nexo.ui.components.ArtworkPalette) =
            open(context, prepareVersion(context, artifactId, colors), artifactId)

        private suspend fun prepareVersion(context: Context, id: String, colors: io.github.mangi.nexo.ui.components.ArtworkPalette) =
            withContext(Dispatchers.IO) {
                val access = VerifiedArtifactFiles(context)
                val label = access.record(id)?.label ?: error("作品记录不存在")
                val ext = label.substringAfterLast('.', "").lowercase()
                val kind = classifyRichCodeBlock(ext, "x")
                if (kind == null || ext in setOf("html", "htm", "xhtml", "svg")) {
                    NexoWebArtworkStore.prepareArtifact(context, id)
                } else {
                    val html = artworkHtml(kind, access.readText(id), ext, colors)
                    NexoWebArtworkStore.prepareSource(context, html, "html", label)
                }
            }

        private suspend fun open(context: Context, bundle: NexoWebArtworkBundle, sourceArtifact: String? = null) {
            val appearance = AppearanceSettingsRepository.settings()
            withContext(Dispatchers.Main) { context.startActivity(Intent(context, io.github.mangi.nexo.ui.screens.artwork.NexoWebArtworkActivity::class.java)
                .putExtra("bundle", bundle.id).putExtra("sourceArtifact", sourceArtifact).putExtra("appearance", Json.encodeToString(AppearanceSettings.serializer(), appearance))
                .apply { if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }) }
        }
    }
}
