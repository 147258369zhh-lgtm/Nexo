package io.github.mangi.nexo.agent.plugin2

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.webkit.MimeTypeMap
import android.webkit.WebView
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Normalizes HTML `<input type="file" accept="...">` entries (MIME patterns and file extensions)
 * into clean MIME types accepted by Android's `OpenDocument` / `OpenMultipleDocuments` contracts.
 */
fun normalizeFileChooserMimeTypes(rawAcceptTypes: Array<String>?): Array<String> {
    if (rawAcceptTypes == null || rawAcceptTypes.isEmpty()) return arrayOf("*/*")
    val resolved = linkedSetOf<String>()
    val mimeMap = MimeTypeMap.getSingleton()
    for (entry in rawAcceptTypes) {
        for (token in entry.split(',')) {
            val clean = token.trim().lowercase()
            if (clean.isEmpty()) continue
            when {
                clean == "*/*" || clean == "*" -> return arrayOf("*/*")
                clean.contains('/') -> resolved += clean
                clean.startsWith('.') -> {
                    val ext = clean.removePrefix(".")
                    val mapped = mimeMap.getMimeTypeFromExtension(ext)
                        ?: when (ext) {
                            "png" -> "image/png"
                            "jpg", "jpeg" -> "image/jpeg"
                            "webp" -> "image/webp"
                            "gif" -> "image/gif"
                            "pdf" -> "application/pdf"
                            "json" -> "application/json"
                            "csv" -> "text/csv"
                            "txt", "md" -> "text/plain"
                            else -> null
                        }
                    if (mapped != null) resolved += mapped
                }
            }
        }
    }
    return if (resolved.isEmpty()) arrayOf("*/*") else resolved.toTypedArray()
}

private fun findHostActivity(context: Context): Activity? {
    var cursor: Context? = context
    while (cursor is ContextWrapper) {
        if (cursor is Activity) return cursor
        cursor = cursor.baseContext
    }
    return cursor as? Activity
}

/**
 * Safely captures the current plugin WebView / host Activity window via Android [PixelCopy]
 * (API 26+) with a software `view.draw(canvas)` fallback, strictly bounded to <= 1920px / <= 2MB.
 * Never invokes root, shell, or accessibility services.
 */
suspend fun capturePluginWindowBounded(
    context: Context,
    webView: WebView?,
    params: JSONObject = JSONObject(),
): EncodedPluginImage? {
    val maxDim = params.optInt("maxDimension", MiniAppMediaCapabilities.DEFAULT_MAX_DIMENSION)
    val quality = params.optInt("quality", MiniAppMediaCapabilities.DEFAULT_JPEG_QUALITY)
    val format = params.optString("format", "jpeg")
    val captureFullWindow = params.optString("scope", "plugin").trim().equals("window", ignoreCase = true)

    val bitmap = withContext(Dispatchers.Main) {
        val targetView = if (captureFullWindow) {
            findHostActivity(context)?.window?.decorView ?: webView
        } else {
            webView ?: findHostActivity(context)?.window?.decorView
        } ?: return@withContext null

        val w = targetView.width
        val h = targetView.height
        if (w <= 0 || h <= 0) return@withContext null

        val window = findHostActivity(context)?.window
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && window != null) {
            val pixelCopyBmp = captureViaPixelCopy(window, targetView, w, h)
            if (pixelCopyBmp != null) return@withContext pixelCopyBmp
        }
        runCatching {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                targetView.draw(Canvas(bmp))
                bmp
            } catch (t: Throwable) {
                bmp.recycle()
                throw t
            }
        }.getOrNull()
    } ?: return null

    return withContext(Dispatchers.IO) {
        try {
            MiniAppMediaCapabilities.encodeBitmapBounded(
                source = bitmap,
                maxDimension = maxDim,
                quality = quality,
                format = format,
            )
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }
}

private suspend fun captureViaPixelCopy(
    window: android.view.Window,
    targetView: android.view.View,
    width: Int,
    height: Int,
): Bitmap? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
    val loc = IntArray(2)
    targetView.getLocationInWindow(loc)
    val rect = Rect(loc[0], loc[1], loc[0] + width, loc[1] + height)
    if (rect.isEmpty) return null
    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val ok = withTimeoutOrNull(2_500L) {
        suspendCancellableCoroutine<Boolean> { cont ->
            try {
                PixelCopy.request(
                    window,
                    rect,
                    bmp,
                    { copyResult ->
                        if (cont.isActive) cont.resume(copyResult == PixelCopy.SUCCESS)
                    },
                    Handler(Looper.getMainLooper()),
                )
            } catch (_: Throwable) {
                if (cont.isActive) cont.resume(false)
            }
        }
    } == true
    return if (ok) {
        bmp
    } else {
        bmp.recycle()
        null
    }
}
