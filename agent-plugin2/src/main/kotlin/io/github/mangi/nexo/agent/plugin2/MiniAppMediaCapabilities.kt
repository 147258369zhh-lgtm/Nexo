package io.github.mangi.nexo.agent.plugin2

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class EncodedPluginImage(
    val mimeType: String,
    val width: Int,
    val height: Int,
    val base64: String,
    val dataUrl: String,
    val bytes: Int,
) {
    fun toJson(extra: JSONObject.() -> Unit = {}): JSONObject = JSONObject()
        .put("ok", true)
        .put("mimeType", mimeType)
        .put("width", width)
        .put("height", height)
        .put("bytes", bytes)
        .put("base64", base64)
        .put("dataUrl", dataUrl)
        .apply(extra)
}

internal data class LatestScreenshotEntry(
    val uri: Uri,
    val displayName: String,
    val takenAtMs: Long,
    val mimeType: String,
)

/**
 * Permission-gated media, screenshot, screen-capture, clipboard, and notification capabilities
 * for Plugin 2.0 Mini Apps. All callers must pass the MiniApp capability broker and Option B PolicyEngine.
 * Never touches root, shell, or accessibility hooks.
 */
class MiniAppMediaCapabilities(
    private val appContext: Context,
    private val latestScreenshotOverride: (suspend (JSONObject) -> JSONObject)? = null,
    private val clipboardReaderOverride: (() -> String?)? = null,
    private val clipboardWriterOverride: ((String) -> Unit)? = null,
    private val notifierOverride: ((Plugin2Record, String, String, String) -> JSONObject)? = null,
    private val shareOverride: ((record: Plugin2Record, text: String, title: String, workspaceFile: java.io.File?) -> JSONObject)? = null,
) {

    suspend fun readLatestScreenshot(params: JSONObject = JSONObject()): JSONObject {
        latestScreenshotOverride?.let { return it(params) }
        if (!hasMediaReadPermission(appContext)) {
            throw Plugin2InvocationDenied(
                "应用尚未获得系统图片读取权限，请先授予相册/图片访问权限",
                "PLUGIN2_ANDROID_PERMISSION_REQUIRED",
            )
        }
        return withContext(Dispatchers.IO) {
            val index = params.optInt("index", 0).coerceIn(0, MAX_SCREENSHOT_INDEX)
            val maxAgeSeconds = params.optLong("maxAgeSeconds", 0L).coerceAtLeast(0L)
            val entry = queryLatestScreenshot(index = index, maxAgeSeconds = maxAgeSeconds)
                ?: return@withContext JSONObject()
                    .put("ok", false)
                    .put("code", "PLUGIN2_SCREENSHOT_NOT_FOUND")
                    .put("error", "未在设备截图目录找到符合条件的截图")
            val encoded = decodeAndBoundImage(
                openStream = { appContext.contentResolver.openInputStream(entry.uri) },
                maxDimension = params.optInt("maxDimension", DEFAULT_MAX_DIMENSION),
                quality = params.optInt("quality", DEFAULT_JPEG_QUALITY),
                format = params.optString("format", "jpeg"),
            ) ?: return@withContext JSONObject()
                .put("ok", false)
                .put("code", "PLUGIN2_IMAGE_DECODE_FAILED")
                .put("error", "无法解码截图文件：${entry.displayName}")
            encoded.toJson {
                put("takenAt", entry.takenAtMs)
                put("displayName", entry.displayName)
                put("fileName", entry.displayName)
            }
        }
    }

    suspend fun captureScreen(
        record: Plugin2Record,
        params: JSONObject,
        permissions: MiniAppPermissionStore,
        windowCapture: (suspend (JSONObject) -> EncodedPluginImage?)?,
    ): JSONObject {
        val requestedSource = params.optString("source", "window").trim().lowercase(Locale.ROOT)
        if (requestedSource != "latest_screenshot" && windowCapture != null) {
            val captured = windowCapture(params)
            if (captured != null) {
                return captured.toJson { put("source", "window") }
            }
        }
        val allowFallback = requestedSource == "latest_screenshot" ||
            params.optBoolean("fallbackToLatestScreenshot", true)
        if (allowFallback && permissions.isGranted(record, MiniAppPermissions.MEDIA_READ)) {
            val shot = readLatestScreenshot(params)
            if (shot.optBoolean("ok", false)) {
                return shot.put("source", "latest_screenshot")
            }
        }
        throw Plugin2InvocationDenied(
            "当前无法直接截取应用画面；请在前台插件页面中调用，或授予 media_read 后读取最新截图",
            "PLUGIN2_SCREEN_CAPTURE_UNAVAILABLE",
        )
    }

    suspend fun readClipboard(): JSONObject {
        clipboardReaderOverride?.let { reader ->
            val text = reader().orEmpty().take(MAX_CLIPBOARD_CHARS)
            return JSONObject()
                .put("ok", true)
                .put("text", text)
                .put("hasText", text.isNotEmpty())
                .put("length", text.length)
        }
        val text = onMain {
            val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = cm?.primaryClip
            if (clip == null || clip.itemCount == 0) ""
            else clip.getItemAt(0)?.coerceToText(appContext)?.toString().orEmpty()
        }.take(MAX_CLIPBOARD_CHARS)
        return JSONObject()
            .put("ok", true)
            .put("text", text)
            .put("hasText", text.isNotEmpty())
            .put("length", text.length)
    }

    suspend fun writeClipboard(params: JSONObject): JSONObject {
        val text = params.optString("text", "")
        require(text.length <= MAX_CLIPBOARD_CHARS) { "剪贴板文本超过 ${MAX_CLIPBOARD_CHARS} 字上限" }
        val label = params.optString("label", "Nexo Plugin").trim().take(64).ifBlank { "Nexo Plugin" }
        clipboardWriterOverride?.let { writer ->
            writer(text)
            return JSONObject().put("ok", true).put("length", text.length)
        }
        onMain {
            val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: error("系统剪贴板服务不可用")
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
        }
        return JSONObject().put("ok", true).put("length", text.length)
    }

    fun notify(record: Plugin2Record, params: JSONObject): JSONObject {
        val title = params.optString("title", "").trim().take(120)
            .ifBlank { record.manifest.name.resolve() }
        val body = params.optString("body", "").ifBlank { params.optString("message", "") }.trim().take(500)
        require(body.isNotEmpty()) { "通知内容 body 不能为空" }
        val rawChannel = params.optString("channel", "default").trim().lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_-]"), "_").take(32).ifBlank { "default" }
        val channelId = if (rawChannel == "default") DEFAULT_NOTIFY_CHANNEL_ID else "${DEFAULT_NOTIFY_CHANNEL_PREFIX}_$rawChannel"

        notifierOverride?.let { return it(record, title, body, channelId) }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return JSONObject()
                .put("ok", false)
                .put("posted", false)
                .put("code", "PLUGIN2_ANDROID_PERMISSION_REQUIRED")
                .put("error", "系统通知权限未开启，请在系统设置中允许 Nexo 发送通知")
        }
        val manager = appContext.getSystemService(NotificationManager::class.java)
            ?: return JSONObject().put("ok", false).put("posted", false).put("error", "系统通知服务不可用")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager.getNotificationChannel(channelId) == null) {
            val chName = if (rawChannel == "default") "微应用通知" else "微应用通知 · $rawChannel"
            manager.createNotificationChannel(
                NotificationChannel(channelId, chName, NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        val smallIcon = appContext.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.ic_dialog_info
        val notificationId = ((record.id.hashCode() * 31) + (System.currentTimeMillis() and 0x7FFF).toInt()) and 0x7FFFFFFF
        val notification = NotificationCompat.Builder(appContext, channelId)
            .setSmallIcon(smallIcon)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSubText(record.manifest.name.resolve())
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        return try {
            manager.notify(notificationId, notification)
            JSONObject()
                .put("ok", true)
                .put("posted", true)
                .put("notificationId", notificationId)
                .put("channel", channelId)
        } catch (sec: SecurityException) {
            JSONObject()
                .put("ok", false)
                .put("posted", false)
                .put("code", "PLUGIN2_ANDROID_PERMISSION_REQUIRED")
                .put("error", sec.message ?: "系统拒绝发送通知")
        }
    }

    suspend fun share(
        record: Plugin2Record,
        params: JSONObject,
        workspaceTools: MiniAppWorkspaceTools,
        permissions: MiniAppPermissionStore,
        launchShareIntent: (suspend (Intent, String) -> Boolean)? = null,
    ): JSONObject {
        val text = params.optString("text", "").trim()
        val title = params.optString("title", "").trim().take(120)
            .ifBlank { record.manifest.name.resolve() }
        val rawPath = params.optString("path", "").trim()
        if (text.isEmpty() && rawPath.isEmpty()) {
            throw Plugin2InvocationDenied("share.send 至少需要提供 text 或 path", "PLUGIN2_SHARE_EMPTY")
        }
        if (text.length > MAX_CLIPBOARD_CHARS) {
            throw Plugin2InvocationDenied("分享文本超过 ${MAX_CLIPBOARD_CHARS} 字上限", "PLUGIN2_SHARE_TOO_LARGE")
        }
        if (rawPath.isNotEmpty()) {
            val normalizedRaw = rawPath.replace('\\', '/').lowercase(Locale.ROOT)
            if ("/data/data" in normalizedRaw || "/data/user/" in normalizedRaw) {
                throw Plugin2InvocationDenied("禁止分享应用私有目录文件", "PLUGIN2_WORKSPACE_PATH_ESCAPED")
            }
            if (!permissions.isGranted(record, MiniAppPermissions.WORKSPACE_TOOLS)) {
                throw Plugin2InvocationDenied(
                    "分享 /workspace 文件需要授予 workspace.tools 权限",
                    "PLUGIN2_PERMISSION_NOT_GRANTED",
                )
            }
            val (file, guestPath) = workspaceTools.resolveConfinedPath(rawPath, allowRoot = false)
            if (!file.isFile || !file.canRead()) {
                throw Plugin2InvocationDenied("待分享的工作区文件不存在或不可读：$guestPath", "PLUGIN2_WORKSPACE_FILE_UNREADABLE")
            }
            shareOverride?.let { return it(record, text, title, file) }
            val mime = MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT))
                ?: workspaceTools.mimeTypeForName(file.name)
            val contentUri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.files", file)
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, contentUri)
                putExtra(Intent.EXTRA_TITLE, title)
                putExtra(Intent.EXTRA_SUBJECT, title)
                if (text.isNotEmpty()) putExtra(Intent.EXTRA_TEXT, text)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val launched = dispatchShareIntent(sendIntent, title, launchShareIntent)
            return JSONObject()
                .put("ok", launched)
                .put("shared", launched)
                .put("kind", "file")
                .put("title", title)
                .put("path", guestPath)
                .put("mimeType", mime)
                .put("bytes", file.length())
        }
        shareOverride?.let { return it(record, text, title, null) }
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TITLE, title)
        }
        val launched = dispatchShareIntent(sendIntent, title, launchShareIntent)
        return JSONObject()
            .put("ok", launched)
            .put("shared", launched)
            .put("kind", "text")
            .put("title", title)
            .put("length", text.length)
    }

    private suspend fun dispatchShareIntent(
        sendIntent: Intent,
        chooserTitle: String,
        launchShareIntent: (suspend (Intent, String) -> Boolean)?,
    ): Boolean {
        if (launchShareIntent != null) return launchShareIntent(sendIntent, chooserTitle)
        return try {
            onMain {
                val chooser = Intent.createChooser(sendIntent, chooserTitle).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                appContext.startActivity(chooser)
                true
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: android.content.ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun queryLatestScreenshot(index: Int, maxAgeSeconds: Long): LatestScreenshotEntry? {
        val resolver = appContext.contentResolver
        val projection = buildList {
            add(MediaStore.Images.Media._ID)
            add(MediaStore.Images.Media.DISPLAY_NAME)
            add(MediaStore.Images.Media.DATE_ADDED)
            add(MediaStore.Images.Media.DATE_MODIFIED)
            add(MediaStore.Images.Media.DATE_TAKEN)
            add(MediaStore.Images.Media.MIME_TYPE)
            add(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Images.Media.RELATIVE_PATH)
            }
        }.toTypedArray()
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media.DATE_MODIFIED} DESC"
        val cutoffMs = if (maxAgeSeconds > 0L) System.currentTimeMillis() - TimeUnit.SECONDS.toMillis(maxAgeSeconds) else 0L

        resolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, projection, null, null, sortOrder)?.use { cursor ->
            return selectScreenshot(cursor, index, cutoffMs)
        }
        return null
    }

    internal fun selectScreenshot(cursor: android.database.Cursor, index: Int, cutoffMs: Long): LatestScreenshotEntry? {
        val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
        val nameIdx = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
        val addedIdx = cursor.getColumnIndex(MediaStore.Images.Media.DATE_ADDED)
        val modIdx = cursor.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)
        val takenIdx = cursor.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN)
        val mimeIdx = cursor.getColumnIndex(MediaStore.Images.Media.MIME_TYPE)
        val bucketIdx = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
        val relIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
        } else -1

        var matched = 0
        var scanned = 0
        while (scanned < 250 && cursor.moveToNext()) {
            scanned++
            val displayName = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else ""
            val bucket = if (bucketIdx >= 0) cursor.getString(bucketIdx).orEmpty() else ""
            val relPath = if (relIdx >= 0) cursor.getString(relIdx).orEmpty() else ""
            if (!isScreenshotMediaEntry(relPath, bucket, displayName)) continue

            val takenRaw = if (takenIdx >= 0) cursor.getLong(takenIdx) else 0L
            val addedRaw = if (addedIdx >= 0) cursor.getLong(addedIdx) * 1000L else 0L
            val modRaw = if (modIdx >= 0) cursor.getLong(modIdx) * 1000L else 0L
            val timestampMs = when {
                takenRaw > 0L -> takenRaw
                addedRaw > 0L -> addedRaw
                else -> modRaw
            }
            // MediaStore sorts by insertion time. An older photo can be imported today.
            if (cutoffMs > 0L && timestampMs in 1 until cutoffMs) continue
            if (matched == index) {
                val id = cursor.getLong(idIdx)
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                val mime = (if (mimeIdx >= 0) cursor.getString(mimeIdx) else null)
                    ?.takeIf(String::isNotBlank) ?: "image/png"
                return LatestScreenshotEntry(uri, displayName.ifBlank { "screenshot_$id.png" }, timestampMs, mime)
            }
            matched++
        }
        return null
    }

    private suspend fun <T> onMain(block: () -> T): T = withTimeout(3_000L) {
        withContext(Dispatchers.Main.immediate) { block() }
    }

    companion object {
        const val DEFAULT_MAX_DIMENSION = 1920
        const val MIN_MAX_DIMENSION = 256
        const val MAX_ALLOWED_DIMENSION = 1920
        const val DEFAULT_JPEG_QUALITY = 85
        const val MAX_IMAGE_BYTES = 2 * 1024 * 1024
        const val MAX_CLIPBOARD_CHARS = 128 * 1024
        private const val MAX_SCREENSHOT_INDEX = 10
        const val DEFAULT_NOTIFY_CHANNEL_ID = "nexo_plugin2_notifications"
        private const val DEFAULT_NOTIFY_CHANNEL_PREFIX = "nexo_plugin2"

        fun requiredMediaReadPermissions(): Array<String> = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
            )
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        fun hasMediaReadPermission(context: Context): Boolean = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
            else ->
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }

        internal fun isScreenshotMediaEntry(relativePath: String, bucketName: String, displayName: String): Boolean {
            val rel = relativePath.replace('\\', '/').lowercase(Locale.ROOT)
            val bucket = bucketName.lowercase(Locale.ROOT)
            val name = displayName.lowercase(Locale.ROOT)
            return "screenshot" in rel ||
                "screenshots" in bucket ||
                "截屏" in bucket ||
                "截图" in bucket ||
                "截屏" in rel ||
                name.startsWith("screenshot") ||
                name.startsWith("screen_") ||
                name.contains("截屏") ||
                name.contains("截图")
        }

        fun resolveDisplayName(context: Context, uri: Uri): String {
            runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) c.getString(idx)?.takeIf(String::isNotBlank)?.let { return it }
                    }
                }
            }
            return uri.lastPathSegment?.substringAfterLast('/')?.takeIf(String::isNotBlank) ?: "image.jpg"
        }

        fun encodeImageUri(
            context: Context,
            uri: Uri,
            params: JSONObject = JSONObject(),
        ): JSONObject {
            val fileName = resolveDisplayName(context, uri)
            val encoded = decodeAndBoundImage(
                openStream = { context.contentResolver.openInputStream(uri) },
                maxDimension = params.optInt("maxDimension", DEFAULT_MAX_DIMENSION),
                quality = params.optInt("quality", DEFAULT_JPEG_QUALITY),
                format = params.optString("format", "jpeg"),
            ) ?: return JSONObject()
                .put("ok", false)
                .put("code", "PLUGIN2_IMAGE_DECODE_FAILED")
                .put("error", "无法读取或解码所选图片：$fileName")
            return encoded.toJson { put("fileName", fileName) }
        }

        fun decodeAndBoundImage(
            openStream: () -> InputStream?,
            maxDimension: Int = DEFAULT_MAX_DIMENSION,
            quality: Int = DEFAULT_JPEG_QUALITY,
            format: String = "jpeg",
            maxOutputBytes: Int = MAX_IMAGE_BYTES,
        ): EncodedPluginImage? {
            val boundedDim = maxDimension.coerceIn(MIN_MAX_DIMENSION, MAX_ALLOWED_DIMENSION)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            // inJustDecodeBounds deliberately returns a null bitmap even for valid images.
            val header = openStream() ?: return null
            header.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sampleSize = 1
            while (max(bounds.outWidth / sampleSize, bounds.outHeight / sampleSize) > boundedDim * 2) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = openStream()?.use { BitmapFactory.decodeStream(it, null, decodeOpts) } ?: return null
            return try {
                encodeBitmapBounded(decoded, boundedDim, quality, format, maxOutputBytes)
            } finally {
                if (!decoded.isRecycled) decoded.recycle()
            }
        }

        fun encodeBitmapBounded(
            source: Bitmap,
            maxDimension: Int = DEFAULT_MAX_DIMENSION,
            quality: Int = DEFAULT_JPEG_QUALITY,
            format: String = "jpeg",
            maxOutputBytes: Int = MAX_IMAGE_BYTES,
        ): EncodedPluginImage {
            val boundedDim = maxDimension.coerceIn(MIN_MAX_DIMENSION, MAX_ALLOWED_DIMENSION)
            val srcW = source.width.coerceAtLeast(1)
            val srcH = source.height.coerceAtLeast(1)
            val scale = minOf(1f, boundedDim.toFloat() / max(srcW, srcH).toFloat())
            val working = if (scale < 1f) {
                val outW = (srcW * scale).roundToInt().coerceAtLeast(1)
                val outH = (srcH * scale).roundToInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(source, outW, outH, true)
            } else {
                source
            }
            try {
                val limit = maxOutputBytes.coerceAtMost(MAX_IMAGE_BYTES)
                require(limit > 0)
                val wantPng = format.trim().equals("png", ignoreCase = true)
                val startQuality = quality.coerceIn(45, 95)
                var chosenMime = if (wantPng) "image/png" else "image/jpeg"
                var bytes = compressBitmap(working, if (wantPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, startQuality)

                // If PNG exceeds 2MB ceiling, fall back to JPEG and step quality down safely so WebView never OOMs.
                if (bytes.size > limit) {
                    chosenMime = "image/jpeg"
                    for (q in listOf(startQuality.coerceAtMost(82), 70, 58, 45).distinct()) {
                        if (q > startQuality || (!wantPng && q == startQuality)) continue
                        bytes = compressBitmap(working, Bitmap.CompressFormat.JPEG, q)
                        if (bytes.size <= limit) break
                    }
                }
                if (bytes.size > limit) {
                    throw Plugin2InvocationDenied("图片超过输出大小上限", "PLUGIN2_IMAGE_TOO_LARGE")
                }
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                return EncodedPluginImage(
                    mimeType = chosenMime,
                    width = working.width,
                    height = working.height,
                    base64 = b64,
                    dataUrl = "data:$chosenMime;base64,$b64",
                    bytes = bytes.size,
                )
            } finally {
                if (working !== source && !working.isRecycled) {
                    working.recycle()
                }
            }
        }

        private fun compressBitmap(bitmap: Bitmap, format: Bitmap.CompressFormat, quality: Int): ByteArray =
            ByteArrayOutputStream().use { out ->
                if (!bitmap.compress(format, quality, out) || out.size() == 0) {
                    throw Plugin2InvocationDenied("图片编码失败", "PLUGIN2_IMAGE_ENCODE_FAILED")
                }
                out.toByteArray()
            }
    }
}
