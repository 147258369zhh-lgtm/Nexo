package io.github.mangi.nexo.ui.components

import android.annotation.SuppressLint
import android.graphics.*
import android.graphics.Color as AndroidColor
import android.webkit.*
import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextGeometricTransform
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import com.caverock.androidsvg.SVG
import io.github.mangi.nexo.ui.markdown.MarkdownImage
import io.github.mangi.nexo.ui.markdown.MarkdownImageBlock
import io.github.mangi.nexo.ui.model.AgentMessageUi
import io.github.mangi.nexo.ui.screens.artwork.NexoWebArtworkActivity
import io.github.mangi.nexo.ui.screens.artwork.NexoWebArtworkStore
import java.io.ByteArrayInputStream
import java.util.Locale
import kotlinx.coroutines.*
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton

internal enum class ChatRichBlockKind(val title: String) {
    MERMAID("Mermaid 图表"),
    CHART("数据图表"),
    SVG("SVG 矢量图"),
    HTML("HTML 预览"),
    THREE_D("3D / WebGL 预览"),
}

/** Classifies fenced code blocks eligible for bounded inline visual preview. */
internal fun classifyRichCodeBlock(language: String?, code: String): ChatRichBlockKind? {
    var start = 0
    val len = code.length
    while (start < len && code[start].isWhitespace()) start++
    if (start >= len) return null
    val lang = language?.trim()?.lowercase(Locale.ROOT)?.substringBefore(' ')
    return when (lang) {
        "mermaid", "mmd" -> ChatRichBlockKind.MERMAID
        "chart", "echarts", "chartjs", "vega", "vega-lite" -> ChatRichBlockKind.CHART
        "svg" -> ChatRichBlockKind.SVG
        "html", "htm", "xhtml" -> ChatRichBlockKind.HTML
        "threejs", "three", "webgl", "glsl", "frag", "shader" -> ChatRichBlockKind.THREE_D
        null, "", "xml" -> {
            if (code[start] != '<') return null
            val headEnd = (start + 320).coerceAtMost(len)
            val head = code.substring(start, headEnd).lowercase(Locale.ROOT)
            when {
                (head.startsWith("<svg") || (head.startsWith("<?xml") && head.contains("<svg"))) &&
                    code.contains("</svg", ignoreCase = true) -> ChatRichBlockKind.SVG
                head.startsWith("<!doctype html") || head.startsWith("<html") -> ChatRichBlockKind.HTML
                else -> null
            }
        }
        else -> null
    }
}

/** Formats per-reply duration and average generation speed (e.g. `3.2s · 46.8 tok/s`). */
internal fun formatReplyMetrics(durationMs: Long?, tokensPerSec: Double?): String? {
    val dur = durationMs?.takeIf { it > 0L } ?: return null
    val durationText = if (dur >= 60_000L) {
        val mins = dur / 60_000L
        val secs = (dur % 60_000L) / 1000L
        "${mins}m ${secs}s"
    } else {
        String.format(Locale.US, "%.1fs", dur / 1000.0)
    }
    val speed = tokensPerSec?.takeIf { it.isFinite() && it > 0.0 }
    return if (speed != null) {
        "$durationText · ${String.format(Locale.US, "%.1f", speed)} tok/s"
    } else {
        durationText
    }
}

@Composable
internal fun AssistantReplyMetricsBadge(message: AgentMessageUi, modifier: Modifier = Modifier) {
    val label = remember(
        message.upstreamRoute,
        message.modelName,
        message.durationMs,
        message.firstTextMs,
        message.usage?.outputTokens,
    ) {
        val route = (message.upstreamRoute ?: message.modelName)?.trim()?.takeIf { it.isNotBlank() }
        val metrics = formatReplyMetrics(message.durationMs, message.tokensPerSec)
        listOfNotNull(route, metrics).joinToString(" · ").takeIf { it.isNotBlank() }
    } ?: return
    Text(
        text = label,
        style = MiuixTheme.textStyles.footnote2.copy(
            fontSize = 10.5.sp,
            fontFamily = FontFamily.SansSerif,
            fontFeatureSettings = "tnum",
            letterSpacing = (-0.3).sp,
            textGeometricTransform = TextGeometricTransform(scaleX = 0.85f),
        ),
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.68f),
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.padding(start = 6.dp),
    )
}

/** Adaptive multi-image grid: 1 single, 2-col for 2/4, 3-col for 3/5+ images. */
@Composable
internal fun NexoImageGrid(
    uris: List<String>,
    labels: List<String>,
    onOpenImage: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (uris.isEmpty()) return
    if (uris.size == 1) {
        MarkdownImageBlock(
            block = MarkdownImage(0, uris[0], labels.getOrElse(0) { "图片" }),
            modifier = modifier.fillMaxWidth(),
            onInternalOpen = { onOpenImage(0) },
        )
        return
    }
    val columns = if (uris.size == 2 || uris.size == 4) 2 else 3
    val rows = remember(uris, columns) { uris.indices.chunked(columns) }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        rows.forEach { rowIndices ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                rowIndices.forEach { index ->
                    MarkdownImageBlock(
                        block = MarkdownImage(index, uris[index], labels.getOrElse(index) { "图片" }),
                        modifier = Modifier.weight(1f).aspectRatio(1f),
                        fillContainer = true,
                        onInternalOpen = { onOpenImage(index) },
                    )
                }
                repeat(columns - rowIndices.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
internal fun ChatRichBlockCard(
    kind: ChatRichBlockKind,
    code: String,
    language: String?,
    modifier: Modifier = Modifier,
    previewHeight: Dp = 272.dp,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    val colors = MiuixTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    var showSource by remember(code, kind) { mutableStateOf(false) }
    var fullscreen by remember(code, kind) { mutableStateOf(false) }
    var interactLocked by remember(code, kind) { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    var fallbackError by remember(code, kind) { mutableStateOf<String?>(null) }
    LaunchedEffect(copied) { if (copied) { delay(1_400); copied = false } }

    val cardRadius = if (kind == ChatRichBlockKind.HTML || kind == ChatRichBlockKind.THREE_D) 18.dp else 14.dp
    val headerWeight = if (kind == ChatRichBlockKind.HTML) FontWeight.Normal else FontWeight.Medium
    val shape = remember(cardRadius) { smoothShape(cardRadius) }
    val supportsInteractiveLock = kind == ChatRichBlockKind.THREE_D || kind == ChatRichBlockKind.HTML
    val icon: ImageVector = when (kind) {
        ChatRichBlockKind.MERMAID -> Icons.Rounded.AccountTree
        ChatRichBlockKind.CHART -> Icons.Rounded.BarChart
        ChatRichBlockKind.SVG -> Icons.Rounded.AutoAwesome
        ChatRichBlockKind.HTML -> Icons.Rounded.Language
        ChatRichBlockKind.THREE_D -> Icons.Rounded.ViewInAr
    }
    Column(
        modifier = modifier.fillMaxWidth()
            .nexoGlassSurface(cornerRadius = cardRadius, elevated = false, shadowElevation = 1.5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().background(colors.surfaceContainerHigh.copy(alpha = 0.45f))
                .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(icon, null, Modifier.size(15.dp), tint = colors.primary)
            Text(kind.title, Modifier.weight(1f), style = MiuixTheme.textStyles.footnote1.copy(fontWeight = headerWeight), color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (supportsInteractiveLock && !showSource && fallbackError == null) {
                val lockShape = RoundedCornerShape(10.dp)
                Row(
                    modifier = Modifier
                        .clip(lockShape)
                        .background(if (interactLocked) colors.primary.copy(alpha = 0.16f) else colors.surface.copy(alpha = 0.65f))
                        .border(0.5.dp, if (interactLocked) colors.primary.copy(alpha = 0.45f) else colors.outline.copy(alpha = 0.25f), lockShape)
                        .clickable { interactLocked = !interactLocked }
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        imageVector = if (interactLocked) Icons.Rounded.TouchApp else Icons.Rounded.OpenWith,
                        contentDescription = if (interactLocked) "释放滚动" else "锁定操控",
                        tint = if (interactLocked) colors.primary else colors.onSurfaceVariantSummary,
                        modifier = Modifier.size(12.dp),
                    )
                    Text(
                        text = if (interactLocked) "操控中" else "操控",
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontSize = 11.sp,
                            fontWeight = if (interactLocked) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = if (interactLocked) colors.primary else colors.onSurfaceVariantSummary,
                    )
                }
            }
            RichModeToggle(showSource = showSource, onToggle = { showSource = it })
            IconButton(
                onClick = {
                    val artworkHtml = if (kind == ChatRichBlockKind.THREE_D) {
                        buildRichPreviewHtml(kind, code, dark, colorToHex(colors.primary), colorToHex(colors.onSurface), colorToHex(colors.surface), language)
                    } else null
                    if (artworkHtml != null) {
                        scope.launch {
                            try { NexoWebArtworkActivity.openSource(context, artworkHtml, "html") }
                            catch (c: CancellationException) { throw c }
                            catch (_: Exception) { fullscreen = true }
                        }
                    } else if ((kind == ChatRichBlockKind.HTML || kind == ChatRichBlockKind.SVG) && NexoWebArtworkStore.accepts(language, code)) {
                        scope.launch {
                            try { NexoWebArtworkActivity.openSource(context, code, language) }
                            catch (c: CancellationException) { throw c }
                            catch (_: Exception) { fullscreen = true }
                        }
                    } else fullscreen = true
                },
                minWidth = 30.dp, minHeight = 30.dp,
            ) { Icon(Icons.Rounded.Fullscreen, "全屏", Modifier.size(16.dp), tint = colors.onSurfaceVariantSummary) }
            IconButton(
                onClick = { @Suppress("DEPRECATION") clipboard.setText(AnnotatedString(code)); copied = true },
                minWidth = 30.dp, minHeight = 30.dp,
            ) {
                Icon(if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy, "复制源码", Modifier.size(14.dp),
                    tint = if (copied) colors.primary else colors.onSurfaceVariantSummary)
            }
        }
        Box(Modifier.fillMaxWidth().height(0.5.dp).background(colors.outline.copy(alpha = 0.22f)))
        if (showSource || fallbackError != null) {
            Column(Modifier.fillMaxWidth()) {
                fallbackError?.let { msg ->
                    Row(Modifier.fillMaxWidth().background(colors.surfaceContainerHigh.copy(alpha = 0.5f)).padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(msg, Modifier.weight(1f), style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                        NexoCompactAction(text = "重试", onClick = { fallbackError = null; showSource = false })
                    }
                }
                SelectionContainer {
                    Text(code, Modifier.fillMaxWidth().heightIn(max = previewHeight).verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(12.dp),
                        style = MiuixTheme.textStyles.footnote1.copy(fontFamily = FontFamily.Monospace, lineHeight = 19.sp), color = colors.onSurface)
                }
            }
        } else {
            RichBlockVisualContent(
                kind = kind,
                code = code,
                language = language,
                dark = dark,
                primaryHex = colorToHex(colors.primary),
                onSurfaceHex = colorToHex(colors.onSurface),
                bgHex = colorToHex(colors.surface),
                modifier = Modifier.fillMaxWidth().height(previewHeight),
                inlineInList = true,
                interactLocked = interactLocked,
            ) { fallbackError = it }
        }
    }
    if (fullscreen) {
        NexoMediaPreviewWindow(onDismiss = { fullscreen = false }) {
            Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).nexoGlassSurface(cornerRadius = 20.dp, elevated = true).padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(kind.title, Modifier.weight(1f), style = MiuixTheme.textStyles.body2.copy(fontWeight = headerWeight))
                    IconButton(onClick = { fullscreen = false }, minWidth = 36.dp, minHeight = 36.dp) {
                        Icon(Icons.Rounded.Close, "关闭全屏", Modifier.size(20.dp), tint = colors.onSurface)
                    }
                }
                Box(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 8.dp, vertical = 4.dp).clip(shape)) {
                    RichBlockVisualContent(
                        kind = kind,
                        code = code,
                        language = language,
                        dark = dark,
                        primaryHex = colorToHex(colors.primary),
                        onSurfaceHex = colorToHex(colors.onSurface),
                        bgHex = colorToHex(colors.surface),
                        modifier = Modifier.fillMaxSize(),
                        inlineInList = false,
                        interactLocked = true,
                    ) {
                        Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }
}

@Composable
private fun RichModeToggle(showSource: Boolean, onToggle: (Boolean) -> Unit) {
    val colors = MiuixTheme.colorScheme
    val pillShape = RoundedCornerShape(10.dp)
    Row(
        modifier = Modifier
            .clip(pillShape)
            .background(colors.surface.copy(alpha = 0.7f))
            .border(0.5.dp, colors.outline.copy(alpha = 0.25f), pillShape)
            .padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        listOf(false to "预览", true to "源码").forEach { (isSrc, label) ->
            val selected = showSource == isSrc
            Text(
                text = label,
                style = MiuixTheme.textStyles.footnote2.copy(
                    fontSize = 11.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                ),
                color = if (selected) colors.primary else colors.onSurfaceVariantSummary,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (selected) colors.primary.copy(alpha = 0.12f) else Color.Transparent)
                    .clickable { onToggle(isSrc) }
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
    }
}

@Composable
private fun RichBlockVisualContent(
    kind: ChatRichBlockKind,
    code: String,
    language: String?,
    dark: Boolean,
    primaryHex: String,
    onSurfaceHex: String,
    bgHex: String,
    modifier: Modifier,
    inlineInList: Boolean = true,
    interactLocked: Boolean = false,
    onFallback: (String) -> Unit,
) {
    if (kind == ChatRichBlockKind.SVG) {
        val nativeBitmap by produceState<Bitmap?>(null, code) {
            value = withContext(Dispatchers.IO) { renderSafeSvgBitmap(code) }
        }
        val bmp = nativeBitmap
        if (bmp != null) {
            Box(
                modifier = modifier.background(MiuixTheme.colorScheme.surface).padding(10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Image(bmp.asImageBitmap(), "SVG", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
            return
        }
    }
    val html = remember(kind, code, language, dark, primaryHex, onSurfaceHex, bgHex) {
        buildRichPreviewHtml(kind, code, dark, primaryHex, onSurfaceHex, bgHex, language)
    }
    key(kind) { RichSandboxedWebView(
        html = html,
        offlineMermaid = kind == ChatRichBlockKind.MERMAID,
        dark = dark,
        inlineInList = inlineInList,
        interactLocked = interactLocked,
        modifier = modifier,
        onCrash = { onFallback("预览进程已重置，已切换到源码视图") },
    ) }
}

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
private fun RichSandboxedWebView(
    html: String,
    offlineMermaid: Boolean,
    dark: Boolean,
    inlineInList: Boolean,
    interactLocked: Boolean,
    modifier: Modifier,
    onCrash: () -> Unit,
) {
    val latestCrash by rememberUpdatedState(onCrash)
    val latestInteractLocked by rememberUpdatedState(interactLocked)
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    val htmlRef = remember { java.util.concurrent.atomic.AtomicReference(html) }
    val loadSeq = remember { java.util.concurrent.atomic.AtomicInteger(0) }
    htmlRef.set(html)
    fun loadHtmlInto(view: WebView, nextHtml: String) {
        htmlRef.set(nextHtml)
        view.tag = nextHtml
        if (offlineMermaid) {
            view.loadUrl("$MERMAID_DOCUMENT_URL?v=${loadSeq.incrementAndGet()}")
        } else {
            view.loadDataWithBaseURL("https://nexo-preview.invalid/", nextHtml, "text/html", "UTF-8", null)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.apply { stopLoading(); loadUrl("about:blank"); destroy() }
            webViewRef = null
        }
    }
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            val appContext = ctx.applicationContext
            WebView(ctx).apply {
                webViewRef = this
                setBackgroundColor(if (dark) AndroidColor.parseColor("#14161B") else AndroidColor.WHITE)
                isVerticalScrollBarEnabled = !inlineInList
                isHorizontalScrollBarEnabled = true
                if (inlineInList) {
                    isNestedScrollingEnabled = true
                    overScrollMode = android.view.View.OVER_SCROLL_NEVER
                    var lastTouchY = 0f
                    setOnTouchListener { view, event ->
                        if (latestInteractLocked) {
                            when (event.actionMasked) {
                                android.view.MotionEvent.ACTION_DOWN,
                                android.view.MotionEvent.ACTION_MOVE,
                                android.view.MotionEvent.ACTION_POINTER_DOWN,
                                -> view.parent?.requestDisallowInterceptTouchEvent(true)
                                android.view.MotionEvent.ACTION_UP,
                                android.view.MotionEvent.ACTION_CANCEL,
                                -> view.parent?.requestDisallowInterceptTouchEvent(false)
                            }
                            return@setOnTouchListener false
                        }
                        when (event.actionMasked) {
                            android.view.MotionEvent.ACTION_DOWN -> {
                                lastTouchY = event.y
                                // Allow parent LazyColumn to intercept vertical drags by default
                                // unless this WebView actually has scrollable content in that direction.
                                view.parent?.requestDisallowInterceptTouchEvent(false)
                            }
                            android.view.MotionEvent.ACTION_MOVE -> {
                                val dy = event.y - lastTouchY
                                lastTouchY = event.y
                                val direction = if (dy < 0f) 1 else -1
                                val canScroll = kotlin.math.abs(dy) > 0.5f && view.canScrollVertically(direction)
                                view.parent?.requestDisallowInterceptTouchEvent(canScroll)
                            }
                            android.view.MotionEvent.ACTION_UP,
                            android.view.MotionEvent.ACTION_CANCEL,
                            -> view.parent?.requestDisallowInterceptTouchEvent(false)
                        }
                        false
                    }
                }
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = false
                    allowFileAccess = false
                    allowContentAccess = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    setSupportMultipleWindows(false)
                    javaScriptCanOpenWindowsAutomatically = false
                    builtInZoomControls = true
                    displayZoomControls = false
                    loadWithOverviewMode = true
                    useWideViewPort = true
                }
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        val rawUrl = request.url?.toString().orEmpty()
                        val scheme = request.url?.scheme?.lowercase(Locale.ROOT)
                        if (scheme == "about" || scheme == "data" || scheme == "blob") return null
                        if (offlineMermaid) {
                            if (request.method == "GET" && isMermaidDocumentUrl(rawUrl)) {
                                return WebResourceResponse(
                                    "text/html",
                                    "UTF-8",
                                    200,
                                    "OK",
                                    mapOf("Cache-Control" to "no-store"),
                                    ByteArrayInputStream(htmlRef.get().toByteArray(Charsets.UTF_8)),
                                )
                            }
                            val asset = mermaidAsset(rawUrl)
                            if (request.method == "GET" && asset != null) {
                                return WebResourceResponse(
                                    "text/javascript",
                                    "UTF-8",
                                    200,
                                    "OK",
                                    mapOf("Cache-Control" to "no-store"),
                                    appContext.assets.open(asset),
                                )
                            }
                            return WebResourceResponse("text/plain", "UTF-8", 403, "Denied", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                        }
                        OfflineWebLibInterceptor.interceptIfBundled(appContext, request)?.let { return it }
                        return if (scheme == "https") null
                        else WebResourceResponse("text/plain", "UTF-8", 403, "Denied", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                    }
                    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                        (view.parent as? android.view.ViewGroup)?.removeView(view)
                        view.destroy()
                        webViewRef = null
                        latestCrash()
                        return true
                    }
                }
                loadHtmlInto(this, html)
            }
        },
        update = { view ->
            if (view.tag != html) {
                loadHtmlInto(view, html)
            }
        },
        onRelease = { view ->
            view.stopLoading()
            view.loadUrl("about:blank")
            view.destroy()
            if (webViewRef === view) webViewRef = null
        },
    )
}

private fun renderSafeSvgBitmap(source: String): Bitmap? = runCatching {
    if (source.length > 512_000 || Regex("<!DOCTYPE|<!ENTITY|<script|<foreignObject", RegexOption.IGNORE_CASE).containsMatchIn(source)) return null
    val doc = Jsoup.parse(source, "", Parser.xmlParser())
    val root = doc.children().singleOrNull { it.normalName() == "svg" } ?: return null
    if (root.getAllElements().size > 1500) return null
    val svg = SVG.getFromString(root.outerHtml())
    val vb = svg.documentViewBox
    val w = (svg.documentWidth.takeIf { it > 0 } ?: vb?.width() ?: 480f).coerceIn(64f, 1200f)
    val h = (svg.documentHeight.takeIf { it > 0 } ?: vb?.height() ?: 320f).coerceIn(64f, 1200f)
    svg.setDocumentWidth(w); svg.setDocumentHeight(h)
    Bitmap.createBitmap(w.toInt(), h.toInt(), Bitmap.Config.ARGB_8888).also { svg.renderToCanvas(Canvas(it)) }
}.getOrNull()

private fun colorToHex(color: Color): String {
    val r = (color.red * 255).toInt().coerceIn(0, 255)
    val g = (color.green * 255).toInt().coerceIn(0, 255)
    val b = (color.blue * 255).toInt().coerceIn(0, 255)
    return String.format(Locale.US, "#%02X%02X%02X", r, g, b)
}
