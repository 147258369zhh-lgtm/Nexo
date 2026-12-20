package io.github.mangi.nexo.agent.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebView
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.roundToInt
import org.json.JSONObject

/**
 * Strict URL scheme guard for agent browser navigations (`navigate` and `tab_new`).
 * Only `http://` and `https://` URLs (including internal `https://workspace.preview.nexo.local/...`
 * for `preview_file`) are permitted; `javascript:`, `file:`, `content:`, `data:`, `intent:` etc.
 * are explicitly rejected.
 */
object BrowserUrlValidator {
    private val ALLOWED_SCHEMES = setOf("http", "https")

    fun validateNavigationUrl(rawUrl: String): Result<String> {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(BrowserSessionFailure("INVALID_ARGUMENT", "URL 不能为空"))
        }
        if (trimmed.any(Char::isISOControl)) {
            return Result.failure(BrowserSessionFailure("INVALID_URL", "URL 包含非法控制字符"))
        }
        val schemePrefix = trimmed.substringBefore(':', missingDelimiterValue = "").lowercase(Locale.ROOT)
        if (schemePrefix !in ALLOWED_SCHEMES || !trimmed.contains("://")) {
            return Result.failure(
                BrowserSessionFailure(
                    "UNSUPPORTED_URL_SCHEME",
                    "仅允许 http:// 或 https:// 网址，已拒绝协议：${schemePrefix.ifBlank { "unknown" }}",
                ),
            )
        }
        val parsed = runCatching { URI(trimmed) }.getOrNull()
        val scheme = parsed?.scheme?.lowercase(Locale.ROOT) ?: schemePrefix
        if (scheme !in ALLOWED_SCHEMES) {
            return Result.failure(
                BrowserSessionFailure("UNSUPPORTED_URL_SCHEME", "仅允许 http:// 或 https:// 网址"),
            )
        }
        val host = parsed?.host?.takeIf(String::isNotBlank) ?: BrowserCookieIsolation.extractHost(trimmed)
        if (host.isBlank()) {
            return Result.failure(BrowserSessionFailure("INVALID_URL", "URL 缺少有效主机名"))
        }
        if (parsed != null && parsed.port != -1 && parsed.port !in 1..65535) {
            return Result.failure(BrowserSessionFailure("INVALID_URL", "URL 端口无效"))
        }
        if (BrowserCookieIsolation.isForbiddenMainBrowserUrl(trimmed)) {
            return Result.failure(BrowserSessionFailure("FORBIDDEN_HOST", "主浏览器禁止访问插件隔离域"))
        }
        return Result.success(trimmed)
    }
}

/**
 * Native WebView capture, trusted touch dispatch, full-page scroll-and-stitch screenshots,
 * MHTML/PDF/Markdown archiving, and per-tab viewport/UA helpers.
 */
internal object BrowserCaptureHelper {
    const val MAX_FULL_PAGE_HEIGHT = 8_000
    const val MAX_FULL_PAGE_TILES = 10
    const val MAX_PDF_PAGES = 20
    const val MIN_VIEWPORT_WIDTH = 320
    const val MAX_VIEWPORT_WIDTH = 1_920
    const val MIN_VIEWPORT_HEIGHT = 480
    const val MAX_VIEWPORT_HEIGHT = 3_000
    private const val ARCHIVE_TIMEOUT_MS = 15_000L

    /** Dispatches a genuine Android touchscreen `ACTION_DOWN` -> `ACTION_UP` at CSS viewport coordinates. */
    fun dispatchTrustedClickOnMain(view: WebView, cssX: Float, cssY: Float): Pair<Float, Float> {
        @Suppress("DEPRECATION")
        val scale = view.scale.takeIf { it > 0.1f } ?: view.resources.displayMetrics.density.coerceAtLeast(1f)
        val maxX = (view.width - 1).coerceAtLeast(1).toFloat()
        val maxY = (view.height - 1).coerceAtLeast(1).toFloat()
        val px = (cssX * scale).coerceIn(0f, maxX)
        val py = (cssY * scale).coerceIn(0f, maxY)
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, px, py, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        val up = MotionEvent.obtain(downTime, downTime + 45L, MotionEvent.ACTION_UP, px, py, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        try {
            view.dispatchTouchEvent(down)
            view.dispatchTouchEvent(up)
        } finally {
            down.recycle()
            up.recycle()
        }
        return px to py
    }

    /** Scroll-and-stitch full-page PNG capture up to [MAX_FULL_PAGE_HEIGHT] px, restoring scroll in `finally`. */
    fun captureFullPage(
        view: WebView,
        appContext: Context?,
        evaluate: (String) -> JSONObject,
        callOnMain: (() -> Bitmap) -> Bitmap,
        checkInterrupted: () -> Unit,
        waitForVisualState: () -> Unit,
    ): Pair<BrowserImage, JSONObject> {
        val info = evaluate(BrowserDomScripts.pageInfo())
        val origX = info.optInt("scroll_x", 0)
        val origY = info.optInt("scroll_y", 0)
        val cssVpHeight = info.optInt("viewport_height", 0).coerceAtLeast(1)
        val cssContentHeight = info.optInt("content_height", cssVpHeight).coerceAtLeast(cssVpHeight)
        val firstTile = callOnMain { BrowserTabManager.drawViewportBitmap(view, appContext, preview = false) }
        val tileW = firstTile.width.coerceAtLeast(1)
        val tileH = firstTile.height.coerceAtLeast(1)
        val pxPerCss = tileH.toFloat() / cssVpHeight.toFloat()
        val totalPxTarget = (cssContentHeight * pxPerCss).roundToInt().coerceIn(tileH, MAX_FULL_PAGE_HEIGHT)
        val truncated = (cssContentHeight * pxPerCss).roundToInt() > MAX_FULL_PAGE_HEIGHT
        if (totalPxTarget <= tileH + 4) {
            val encoded = BrowserTabManager.encodeViewportBitmap(firstTile, preview = false)
            return encoded to JSONObject().put("full_page", true).put("tiles", 1).put("height_truncated", truncated)
        }

        val tiles = mutableListOf<Pair<Int, Bitmap>>()
        try {
            if (origY == 0) {
                tiles += 0 to firstTile
            } else {
                firstTile.recycle()
                evaluate("window.scrollTo(0, 0); return { y: window.scrollY || 0 };")
                waitForVisualState()
                tiles += 0 to callOnMain { BrowserTabManager.drawViewportBitmap(view, appContext, preview = false) }
            }
            var capturedPx = tileH
            var tileCount = 1
            while (capturedPx < totalPxTarget && tileCount < MAX_FULL_PAGE_TILES) {
                checkInterrupted()
                val remainingPx = totalPxTarget - capturedPx
                val nextCssY = ((totalPxTarget - remainingPx) / pxPerCss).roundToInt()
                val scrolled = evaluate("window.scrollTo(0, $nextCssY); return { y: window.scrollY || 0 };")
                val actualCssY = scrolled.optInt("y", nextCssY)
                waitForVisualState()
                val tile = callOnMain { BrowserTabManager.drawViewportBitmap(view, appContext, preview = false) }
                val destY = (actualCssY * pxPerCss).roundToInt().coerceAtMost(totalPxTarget - tileH).coerceAtLeast(0)
                if (tiles.isNotEmpty() && destY <= tiles.last().first) {
                    tile.recycle()
                    break
                }
                tiles += destY to tile
                capturedPx = destY + tileH
                tileCount++
            }
            val finalHeight = tiles.maxOf { (y, bmp) -> y + bmp.height }.coerceIn(tileH, MAX_FULL_PAGE_HEIGHT)
            val stitched = Bitmap.createBitmap(tileW, finalHeight, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(stitched)
                canvas.drawColor(Color.WHITE)
                tiles.forEach { (destY, tile) ->
                    val drawH = (finalHeight - destY).coerceIn(0, tile.height)
                    if (drawH > 0) {
                        val srcRect = Rect(0, 0, tile.width, drawH)
                        val dstRect = Rect(0, destY, tile.width, destY + drawH)
                        canvas.drawBitmap(tile, srcRect, dstRect, null)
                    }
                }
                val encoded = BrowserTabManager.encodeViewportBitmap(stitched, preview = false)
                return encoded to JSONObject()
                    .put("full_page", true)
                    .put("tiles", tiles.size)
                    .put("height_truncated", truncated || capturedPx < totalPxTarget)
            } catch (t: Throwable) {
                stitched.recycle()
                throw t
            }
        } finally {
            tiles.forEach { (_, bmp) -> if (!bmp.isRecycled) bmp.recycle() }
            runCatching { evaluate("window.scrollTo($origX, $origY); return { restored: true };") }
        }
    }

    /** Saves current page as MHTML, PDF, or clean Markdown into `<workspace>/downloads/` and records it. */
    fun saveArchive(
        format: String,
        requestedName: String?,
        tab: BrowserTabState,
        view: WebView,
        appContext: Context?,
        fileTransferBridge: BrowserFileTransferBridge,
        evaluate: (String) -> JSONObject,
        callOnMainUnit: ((() -> Unit) -> Unit),
        waitForVisualState: () -> Unit,
    ): JSONObject {
        val fmt = format.trim().lowercase(Locale.ROOT).ifEmpty { "mhtml" }
        val (ext, mimeType) = when (fmt) {
            "mhtml", "mht" -> "mht" to "multipart/related"
            "pdf" -> "pdf" to "application/pdf"
            "markdown", "md" -> "md" to "text/markdown"
            else -> throw BrowserSessionFailure("INVALID_ARGUMENT", "save_archive format 仅支持 mhtml、pdf 或 markdown")
        }
        val fallbackRoot = appContext?.let { File(it.filesDir, "browser-downloads") }
        val root = fileTransferBridge.getDownloadRootDir() ?: fallbackRoot
            ?: throw BrowserSessionFailure("DOWNLOAD_DIR_UNAVAILABLE", "下载目录不可用")
        if (!root.exists() && !root.mkdirs()) {
            throw BrowserSessionFailure("DOWNLOAD_DIR_CREATE_FAILED", "无法创建下载目录")
        }
        val baseHint = requestedName?.trim()?.takeIf(String::isNotBlank)
            ?: tab.title.takeIf(String::isNotBlank)?.take(60)
            ?: tab.host.takeIf(String::isNotBlank)
            ?: "page"
        val cleanName = fileTransferBridge.sanitizeFileName(baseHint, tab.url, mimeType).let { sanitized ->
            if (sanitized.endsWith(".$ext", ignoreCase = true)) sanitized else "${sanitized.substringBeforeLast('.')}.$ext"
        }
        val targetFile = fileTransferBridge.allocateUniqueFile(root, cleanName)
        when (ext) {
            "mht" -> saveMhtml(view, targetFile, callOnMainUnit)
            "pdf" -> savePdf(view, appContext, targetFile, evaluate, callOnMainUnit, waitForVisualState)
            "md" -> saveMarkdown(tab, targetFile, evaluate)
        }
        if (!targetFile.isFile || targetFile.length() <= 0L) {
            throw BrowserSessionFailure("ARCHIVE_FAILED", "归档文件写入失败")
        }
        val record = fileTransferBridge.recordSavedFile(targetFile, tab.url, mimeType)
        return JSONObject()
            .put("format", if (ext == "mht") "mhtml" else if (ext == "md") "markdown" else "pdf")
            .put("file_name", record.fileName)
            .put("file_path", record.filePath)
            .put("mime_type", record.mimeType)
            .put("size_bytes", record.sizeBytes)
            .put("download_id", record.downloadId)
    }

    private fun saveMhtml(view: WebView, targetFile: File, callOnMainUnit: ((() -> Unit) -> Unit)) {
        val future = CompletableFuture<String?>()
        callOnMainUnit {
            view.saveWebArchive(targetFile.absolutePath, false) { saved -> future.complete(saved) }
        }
        val savedPath = runCatching { future.get(ARCHIVE_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrNull()
        if (savedPath.isNullOrBlank() || !File(savedPath).isFile) {
            throw BrowserSessionFailure("ARCHIVE_FAILED", "MHTML 页面归档失败")
        }
    }

    private fun savePdf(
        view: WebView,
        appContext: Context?,
        targetFile: File,
        evaluate: (String) -> JSONObject,
        callOnMainUnit: ((() -> Unit) -> Unit),
        waitForVisualState: () -> Unit,
    ) {
        val info = evaluate(BrowserDomScripts.pageInfo())
        val origX = info.optInt("scroll_x", 0)
        val origY = info.optInt("scroll_y", 0)
        val cssVpH = info.optInt("viewport_height", 800).coerceAtLeast(1)
        val cssContentH = info.optInt("content_height", cssVpH).coerceAtLeast(cssVpH)
        val pdf = PdfDocument()
        try {
            var pageW = 595
            var pageH = 842
            callOnMainUnit {
                BrowserTabManager.layoutOffscreen(view, appContext)
                val vw = view.width.coerceAtLeast(1)
                val vh = view.height.coerceAtLeast(1)
                pageW = vw
                pageH = vh
            }
            val totalPages = ceil(cssContentH.toDouble() / cssVpH.toDouble()).toInt().coerceIn(1, MAX_PDF_PAGES)
            for (pageIndex in 0 until totalPages) {
                val targetCssY = pageIndex * cssVpH
                evaluate("window.scrollTo(0, $targetCssY); return { y: window.scrollY || 0 };")
                waitForVisualState()
                val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, pageIndex + 1).create()
                val page = pdf.startPage(pageInfo)
                try {
                    callOnMainUnit {
                        page.canvas.drawColor(Color.WHITE)
                        view.draw(page.canvas)
                    }
                } finally {
                    pdf.finishPage(page)
                }
            }
            FileOutputStream(targetFile).use { out -> pdf.writeTo(out) }
        } finally {
            pdf.close()
            runCatching { evaluate("window.scrollTo($origX, $origY); return { restored: true };") }
        }
    }

    private fun saveMarkdown(tab: BrowserTabState, targetFile: File, evaluate: (String) -> JSONObject) {
        val readable = evaluate(BrowserDomScripts.readable(0, 200_000))
        val body = readable.optString("text")
        val content = buildString {
            val title = BrowserTabManager.safeTitle(tab.title).ifBlank { tab.host.ifBlank { "Web Archive" } }
            append("# ").append(title).append("\n\n")
            if (tab.url.isNotBlank()) append("> Source: ").append(tab.url).append("\n\n")
            append(body)
        }
        targetFile.writeText(content, Charsets.UTF_8)
    }

    /** Applies custom viewport dimensions and/or desktop/mobile preset on a tab's WebView. */
    fun applyViewportOnMain(
        view: WebView,
        tab: BrowserTabState,
        appContext: Context?,
        attachedToWindow: Boolean,
        preset: String?,
        width: Int?,
        height: Int?,
        defaultUserAgent: String,
    ): JSONObject {
        val normPreset = preset?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotBlank)
        val resolvedW: Int
        val resolvedH: Int
        when (normPreset) {
            "desktop" -> {
                resolvedW = (width ?: 1_280).coerceIn(MIN_VIEWPORT_WIDTH, MAX_VIEWPORT_WIDTH)
                resolvedH = (height ?: 800).coerceIn(MIN_VIEWPORT_HEIGHT, MAX_VIEWPORT_HEIGHT)
                tab.desktopModeOverride = true
                view.settings.userAgentString = BrowserTabManager.DESKTOP_USER_AGENT
                tab.customUserAgent = BrowserTabManager.DESKTOP_USER_AGENT
            }
            "mobile" -> {
                resolvedW = (width ?: 412).coerceIn(MIN_VIEWPORT_WIDTH, MAX_VIEWPORT_WIDTH)
                resolvedH = (height ?: 915).coerceIn(MIN_VIEWPORT_HEIGHT, MAX_VIEWPORT_HEIGHT)
                tab.desktopModeOverride = false
                val mobileUa = BrowserTabManager.stripWebViewUaToken(defaultUserAgent.ifBlank { view.settings.userAgentString.orEmpty() })
                view.settings.userAgentString = mobileUa
                tab.customUserAgent = mobileUa
            }
            null -> {
                resolvedW = (width ?: view.width.takeIf { it > 0 } ?: 1_080).coerceIn(MIN_VIEWPORT_WIDTH, MAX_VIEWPORT_WIDTH)
                resolvedH = (height ?: view.height.takeIf { it > 0 } ?: 1_920).coerceIn(MIN_VIEWPORT_HEIGHT, MAX_VIEWPORT_HEIGHT)
            }
            else -> throw BrowserSessionFailure("INVALID_ARGUMENT", "preset 仅支持 desktop 或 mobile")
        }
        tab.customViewportWidth = resolvedW
        tab.customViewportHeight = resolvedH
        if (!attachedToWindow) {
            view.measure(
                View.MeasureSpec.makeMeasureSpec(resolvedW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(resolvedH, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, resolvedW, resolvedH)
        } else {
            BrowserTabManager.layoutOffscreen(view, appContext, resolvedW, resolvedH)
        }
        return JSONObject()
            .put("width", resolvedW)
            .put("height", resolvedH)
            .put("preset", normPreset ?: "custom")
            .put("user_agent", view.settings.userAgentString.orEmpty())
    }

    fun applyUserAgentOnMain(
        view: WebView,
        tab: BrowserTabState,
        defaultUserAgent: String,
        explicitUserAgent: String?,
        preset: String?,
        stealth: Boolean,
    ): JSONObject {
        val baseUa = defaultUserAgent.ifBlank { view.settings.userAgentString.orEmpty() }
        val normPreset = preset?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotBlank)
        val targetUa = when {
            !explicitUserAgent.isNullOrBlank() -> explicitUserAgent.filterNot(Char::isISOControl).trim().take(512)
            normPreset == "desktop" -> {
                tab.desktopModeOverride = true
                BrowserTabManager.DESKTOP_USER_AGENT
            }
            normPreset == "mobile" -> {
                tab.desktopModeOverride = false
                if (stealth) BrowserTabManager.stripWebViewUaToken(baseUa) else baseUa
            }
            stealth -> BrowserTabManager.stripWebViewUaToken(baseUa)
            else -> throw BrowserSessionFailure("INVALID_ARGUMENT", "set_user_agent 需要 user_agent、preset 或 stealth=true")
        }
        view.settings.userAgentString = targetUa
        tab.customUserAgent = targetUa
        return JSONObject()
            .put("user_agent", targetUa)
            .put("stealth", stealth || !targetUa.contains("; wv)"))
            .put("preset", normPreset ?: "custom")
    }
}

/**
 * One-shot nonce-guarded `@JavascriptInterface` receiver for `blob:` downloads initiated by
 * WebView `DownloadListener` or captured `<a download href="blob:...">` clicks.
 * Untrusted page JS cannot write arbitrary files without a Kotlin-minted single-use `reqId`.
 */
internal class BrowserBlobDownloadBridge(
    private val fileTransferBridge: BrowserFileTransferBridge,
    private val fallbackRootProvider: () -> File?,
) {
    private class PendingBlob(val writer: BrowserDownloadWriter) {
        var expires = SystemClock.elapsedRealtime() + BLOB_REQUEST_TTL_MS
    }

    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private val pending = mutableMapOf<String, PendingBlob>()

    @Synchronized
    fun mintRequest(fileName: String, mimeType: String, sourceUrl: String): String {
        require(sourceUrl.trim().startsWith("blob:", ignoreCase = true)) { "BLOB_SOURCE_REQUIRED" }
        val id = UUID.randomUUID().toString()
        pending[id] = PendingBlob(
            BrowserDownloadWriter(fileTransferBridge, fileName, mimeType, sourceUrl.take(320), fallbackRootProvider()),
        )
        handler.postDelayed({ expire(id) }, BLOB_REQUEST_TTL_MS)
        return id
    }

    @Synchronized
    private fun expire(id: String) {
        val ticket = pending[id] ?: return
        val remaining = ticket.expires - SystemClock.elapsedRealtime()
        if (remaining > 0) handler.postDelayed({ expire(id) }, remaining)
        else pending.remove(id)?.writer?.close()
    }

    @JavascriptInterface
    @Synchronized
    fun deliverChunk(reqId: String?, base64Chunk: String?, done: Boolean): Boolean {
        val ticket = pending[reqId] ?: return false
        if (SystemClock.elapsedRealtime() >= ticket.expires) {
            pending.remove(reqId)?.writer?.close()
            return false
        }
        return try {
            require(!base64Chunk.isNullOrEmpty() && base64Chunk.length <= MAX_ENCODED_CHUNK)
            ticket.writer.decode(base64Chunk, 0, true)
            if (done) {
                pending.remove(reqId)
                ticket.writer.use { it.publish() }
            } else {
                ticket.expires = SystemClock.elapsedRealtime() + BLOB_REQUEST_TTL_MS
            }
            true
        } catch (failure: Exception) {
            pending.remove(reqId)
            ticket.writer.reject(failure)
            false
        }
    }

    @JavascriptInterface
    @Synchronized
    fun fail(reqId: String?, reason: String?) {
        val writer = pending.remove(reqId)?.writer ?: return
        if (reason == "DOWNLOAD_TOO_LARGE") writer.reject(java.io.IOException(reason)) else writer.close()
    }

    @Synchronized
    fun cancelAll() {
        pending.values.forEach { it.writer.close() }
        pending.clear()
    }

    companion object {
        const val JS_BRIDGE_NAME = "__nexoBlobBridge"
        private const val BLOB_REQUEST_TTL_MS = 30_000L
        private const val MAX_ENCODED_CHUNK = 1024 * 1024
    }
}
