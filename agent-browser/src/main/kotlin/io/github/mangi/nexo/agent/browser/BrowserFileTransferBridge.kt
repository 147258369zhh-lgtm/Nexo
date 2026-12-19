package io.github.mangi.nexo.agent.browser

import java.util.concurrent.atomic.AtomicReference
import android.net.Uri
import android.util.Base64
import android.webkit.MimeTypeMap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

data class BrowserLocalPreviewFile(val mimeType: String, val bytes: ByteArray)

typealias BrowserLocalPreviewResolver = (requestedPath: String) -> BrowserLocalPreviewFile?

object BrowserLocalPreviewPolicy {
    const val PREVIEW_ORIGIN = "https://workspace.preview.nexo.local"
    const val PREVIEW_HOST = "workspace.preview.nexo.local"
    private const val PREVIEW_CSP =
        "default-src 'self' data: blob: 'unsafe-inline' 'unsafe-eval'; connect-src 'self' http://127.0.0.1:* http://localhost:* http://[::1]:* ws://127.0.0.1:* ws://localhost:* ws://[::1]:*; object-src 'none'; frame-src 'none';"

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

    /** Validates a preview path and splits it into (baseDir, entryFileName) without allowing '..' traversal. */
    fun splitBaseAndEntry(rawPath: String): Pair<String, String>? {
        val clean = rawPath.trim().replace('\\', '/')
        if (clean.isEmpty() || clean.any(Char::isISOControl)) return null
        val isAbsolute = clean.startsWith("/")
        val segments = clean.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty() || segments.any { it == ".." }) return null
        val fileName = segments.last()
        val dirSegments = segments.dropLast(1)
        val baseDir = when {
            isAbsolute && dirSegments.isEmpty() -> "/"
            isAbsolute -> "/" + dirSegments.joinToString("/")
            else -> dirSegments.joinToString("/")
        }
        return baseDir to fileName
    }

    /** Extracts a safe relative path under [expectedToken] for workspace.preview.nexo.local requests. */
    fun resolveRequestTarget(url: String, expectedToken: String, baseDir: String): String? {
        if (expectedToken.isEmpty()) return null
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) || !uri.host.equals(PREVIEW_HOST, ignoreCase = true)) return null
        val rawPath = uri.encodedPath ?: return null
        if (rawPath.contains("%2e", ignoreCase = true) || rawPath.contains("%5c", ignoreCase = true)) return null
        val segments = (uri.path ?: return null).trimStart('/').split('/')
        if (segments.size < 2 || segments[0] != expectedToken) return null
        val relSegments = segments.drop(1).filter { it.isNotEmpty() && it != "." }
        if (relSegments.isEmpty() || relSegments.any { it == ".." || '\\' in it || it.any(Char::isISOControl) }) return null
        val rel = relSegments.joinToString("/")
        return when {
            baseDir.isEmpty() -> rel
            baseDir == "/" -> "/$rel"
            else -> "$baseDir/$rel"
        }
    }

    internal fun errorResponse(code: Int, reason: String) = WebResourceResponse(
        "text/plain", "utf-8", code, reason, emptyMap(), ByteArrayInputStream(ByteArray(0)),
    )

    internal fun interceptRequest(request: WebResourceRequest, tab: BrowserTabState): WebResourceResponse {
        if (!request.method.equals("GET", ignoreCase = true)) return errorResponse(403, "Forbidden")
        val resolved = resolveRequestTarget(request.url.toString(), tab.activePreviewToken, tab.activePreviewBaseDir)
            ?: return errorResponse(403, "Forbidden")
        val file = tab.activeLocalPreviewResolver?.invoke(resolved) ?: return errorResponse(404, "Not Found")
        return WebResourceResponse(
            file.mimeType, "utf-8", 200, "OK",
            mapOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff", "Content-Security-Policy" to PREVIEW_CSP),
            ByteArrayInputStream(file.bytes),
        )
    }
}

data class BrowserDownloadRecord(
    val downloadId: String,
    val url: String,
    val fileName: String,
    val filePath: String,
    val mimeType: String,
    val sizeBytes: Long,
    val status: String,
    val error: String? = null,
    val timestampMs: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("download_id", downloadId)
        .put("url", url)
        .put("file_name", fileName)
        .put("file_path", filePath)
        .put("mime_type", mimeType)
        .put("size_bytes", sizeBytes)
        .put("status", status)
        .put("timestamp_ms", timestampMs)
        .apply { error?.takeIf(String::isNotBlank)?.let { put("error", it) } }
}

/**
 * Manages workspace-confined browser file uploads (single-use armed FileChooser queue +
 * HTML5 DataTransfer helpers) and managed in-app downloads (HTTP/HTTPS, `blob:`, `data:`,
 * and MHTML/PDF/Markdown archives) into `<workspace>/downloads/`.
 */
class BrowserFileTransferBridge(
    private val maxDownloadBytesOverride: Long? = null,
    private val maxUploadBytes: Long = DEFAULT_MAX_UPLOAD_BYTES,
) {
    constructor(maxDownloadBytes: Long, maxUploadBytes: Long = DEFAULT_MAX_UPLOAD_BYTES) :
        this(maxDownloadBytesOverride = maxDownloadBytes, maxUploadBytes = maxUploadBytes)

    private val maxDownloadBytes: Long
        get() = maxDownloadBytesOverride ?: configuredMaxDownloadBytes
    private val lock = Any()
    private val downloadRecords = ArrayDeque<BrowserDownloadRecord>()
    private val downloadExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nexo-browser-download").apply { isDaemon = true }
    }

    @Volatile private var downloadRootDir: File? = null
    @Volatile private var allowedUploadRoots: List<File> = emptyList()
    @Volatile private var onDownloadCompleted: ((BrowserDownloadRecord) -> Unit)? = null
    private val onUserDownloadEvent = AtomicReference<((BrowserDownloadRecord) -> Unit)?>()
    @Volatile private var uploadUriProvider: ((File) -> Uri?)? = null

    private data class ArmedUpload(val token: String, val uris: Array<Uri>, val expiresAtMs: Long)
    private var armedUpload: ArmedUpload? = null
    private var lastConsumedToken: String? = null

    fun setDownloadRootDir(dir: File) { downloadRootDir = dir.canonicalFile }
    fun getDownloadRootDir(): File? = downloadRootDir
    fun setAllowedUploadRoots(roots: List<File>) {
        allowedUploadRoots = roots.mapNotNull { runCatching { it.canonicalFile }.getOrNull() }.distinct()
    }
    fun setOnDownloadCompletedListener(listener: ((BrowserDownloadRecord) -> Unit)?) { onDownloadCompleted = listener }
    internal fun observeUserDownloads(listener: (BrowserDownloadRecord) -> Unit): AutoCloseable {
        onUserDownloadEvent.set(listener)
        return AutoCloseable { onUserDownloadEvent.compareAndSet(listener, null) }
    }
    fun setUploadUriProvider(provider: ((File) -> Uri?)?) { uploadUriProvider = provider }

    /** Resolves [rawPath] strictly within [allowedUploadRoots], rejecting traversal, symlinks, and external files. */
    fun resolveAuthorizedUploadFile(rawPath: String): Result<File> {
        val clean = rawPath.trim().replace('\\', '/')
        if (clean.isEmpty() || clean.any(Char::isISOControl)) return Result.failure(IllegalArgumentException("UPLOAD_PATH_INVALID"))
        if (clean.split('/').any { it == ".." }) return Result.failure(SecurityException("UPLOAD_PATH_FORBIDDEN"))
        val roots = allowedUploadRoots
        if (roots.isEmpty()) return Result.failure(SecurityException("UPLOAD_ROOTS_UNCONFIGURED"))
        val candidates = buildList {
            if (clean == "/workspace" || clean.startsWith("/workspace/")) {
                val rel = clean.removePrefix("/workspace").trimStart('/')
                if (rel.isNotEmpty()) roots.forEach { add(File(it, rel)) }
            }
            val direct = File(rawPath.trim())
            if (direct.isAbsolute) add(direct) else roots.forEach { add(File(it, clean)) }
        }
        var foundOutsideRoot = false
        for (candidate in candidates) {
            if (Files.isSymbolicLink(candidate.toPath())) return Result.failure(SecurityException("UPLOAD_PATH_FORBIDDEN"))
            val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: continue
            val withinRoot = roots.any { root -> canonical != root && canonical.toPath().startsWith(root.toPath()) }
            if (!withinRoot) { if (canonical.exists()) foundOutsideRoot = true; continue }
            if (!canonical.exists()) continue
            if (!canonical.isFile || Files.isSymbolicLink(canonical.toPath())) {
                return Result.failure(SecurityException("UPLOAD_PATH_FORBIDDEN"))
            }
            val size = canonical.length()
            if (size <= 0L) return Result.failure(IllegalArgumentException("UPLOAD_FILE_EMPTY"))
            if (size > maxUploadBytes) return Result.failure(IllegalArgumentException("UPLOAD_FILE_TOO_LARGE"))
            return Result.success(canonical)
        }
        return if (foundOutsideRoot) Result.failure(SecurityException("UPLOAD_PATH_FORBIDDEN"))
        else Result.failure(IllegalArgumentException("UPLOAD_FILE_NOT_FOUND"))
    }

    fun armFileChooserUpload(uris: Array<Uri>, ttlMs: Long = DEFAULT_ARMED_UPLOAD_TTL_MS) {
        armFileChooserUploadWithToken(uris, ttlMs)
    }

    internal fun armFileChooserUploadWithToken(uris: Array<Uri>, ttlMs: Long = DEFAULT_ARMED_UPLOAD_TTL_MS): String = synchronized(lock) {
        val token = UUID.randomUUID().toString()
        armedUpload = ArmedUpload(token, uris.copyOf(), System.currentTimeMillis() + ttlMs.coerceIn(1_000L, 60_000L))
        token
    }

    fun consumeArmedUpload(nowMs: Long = System.currentTimeMillis()): Array<Uri>? = synchronized(lock) {
        val pending = armedUpload ?: return null
        armedUpload = null
        if (nowMs > pending.expiresAtMs) return null
        lastConsumedToken = pending.token
        pending.uris
    }

    internal fun wasArmedUploadConsumed(token: String): Boolean = synchronized(lock) {
        lastConsumedToken == token
    }

    internal fun hasArmedUpload(): Boolean = synchronized(lock) { armedUpload != null }

    fun clearArmedUpload() = synchronized(lock) { armedUpload = null }

    internal fun clearArmedUpload(expectedToken: String) = synchronized(lock) {
        if (armedUpload?.token == expectedToken) armedUpload = null
    }

    fun enqueueDownload(
        url: String, userAgent: String? = null, contentDisposition: String? = null,
        mimeType: String? = null, contentLength: Long = -1L, fallbackRootDir: File? = null,
        cookieProvider: (String) -> String? = { null },
    ) {
        downloadExecutor.execute {
            val trimmed = url.trim()
            if (trimmed.startsWith("data:", ignoreCase = true)) {
                captureDataUrlDownloadSync(trimmed, extractDispositionFileName(contentDisposition), mimeType, fallbackRootDir)
            } else {
                captureDownloadSync(trimmed, userAgent, contentDisposition, mimeType, contentLength, fallbackRootDir, cookieProvider)
            }
        }
    }

    /** Captures a `data:[mime][;base64],...` download into `<workspace>/downloads/` up to [MAX_BLOB_DOWNLOAD_BYTES]. */
    fun captureDataUrlDownloadSync(
        dataUrl: String,
        suggestedFileName: String? = null,
        fallbackMimeType: String? = null,
        fallbackRootDir: File? = null,
    ): BrowserDownloadRecord {
        val trimmed = dataUrl.trim()
        val comma = trimmed.indexOf(',')
        if (!trimmed.startsWith("data:", ignoreCase = true) || comma < 5) {
            return recordFailedDownload(trimmed, suggestedFileName, fallbackMimeType, "INVALID_DATA_URL")
        }
        val header = trimmed.substring(5, comma)
        val payload = trimmed.substring(comma + 1)
        val isBase64 = header.split(';').any { it.trim().equals("base64", ignoreCase = true) }
        val parsedMime = header.substringBefore(';').trim().takeIf(String::isNotBlank)
            ?: fallbackMimeType?.trim()?.takeIf(String::isNotBlank)
            ?: "application/octet-stream"
        val bytes = try {
            if (isBase64) {
                val estimated = (payload.length.toLong() * 3L) / 4L
                if (estimated > MAX_BLOB_DOWNLOAD_BYTES) {
                    return recordFailedDownload(trimmed, suggestedFileName, parsedMime, "DOWNLOAD_TOO_LARGE")
                }
                Base64.decode(payload, Base64.DEFAULT)
            } else {
                URLDecoder.decode(payload, "UTF-8").toByteArray(Charsets.UTF_8)
            }
        } catch (err: Exception) {
            return recordFailedDownload(trimmed, suggestedFileName, parsedMime, "DATA_DECODE_FAILED")
        }
        return saveBytesDownload(
            bytes = bytes,
            suggestedFileName = suggestedFileName,
            mimeType = parsedMime,
            sourceUrl = "data:$parsedMime",
            fallbackRootDir = fallbackRootDir,
        )
    }

    /** Saves a base64-encoded `blob:` download delivered from the page bridge up to [MAX_BLOB_DOWNLOAD_BYTES]. */
    fun saveBase64Download(
        base64Data: String,
        suggestedFileName: String? = null,
        mimeType: String? = null,
        sourceUrl: String = "blob:download",
        fallbackRootDir: File? = null,
    ): BrowserDownloadRecord {
        val estimated = (base64Data.length.toLong() * 3L) / 4L
        if (estimated > MAX_BLOB_DOWNLOAD_BYTES) {
            return recordFailedDownload(sourceUrl, suggestedFileName, mimeType, "DOWNLOAD_TOO_LARGE")
        }
        val bytes = try {
            Base64.decode(base64Data, Base64.DEFAULT)
        } catch (_: Exception) {
            return recordFailedDownload(sourceUrl, suggestedFileName, mimeType, "BLOB_DECODE_FAILED")
        }
        return saveBytesDownload(bytes, suggestedFileName, mimeType, sourceUrl, fallbackRootDir)
    }

    internal fun saveBytesDownload(
        bytes: ByteArray,
        suggestedFileName: String?,
        mimeType: String?,
        sourceUrl: String,
        fallbackRootDir: File?,
    ): BrowserDownloadRecord {
        val id = newDownloadId()
        val resolvedMime = mimeType?.substringBefore(';')?.trim()?.takeIf(String::isNotBlank) ?: "application/octet-stream"
        val initialName = sanitizeFileName(suggestedFileName, sourceUrl, resolvedMime)
        if (bytes.isEmpty()) return recordFailedDownload(sourceUrl, initialName, resolvedMime, "DOWNLOAD_EMPTY")
        if (bytes.size.toLong() > MAX_BLOB_DOWNLOAD_BYTES || bytes.size.toLong() > maxDownloadBytes) {
            return recordFailedDownload(sourceUrl, initialName, resolvedMime, "DOWNLOAD_TOO_LARGE")
        }
        val root = downloadRootDir ?: fallbackRootDir
            ?: return recordFailedDownload(sourceUrl, initialName, resolvedMime, "DOWNLOAD_DIR_UNAVAILABLE")
        if (!root.exists() && !root.mkdirs()) {
            return recordFailedDownload(sourceUrl, initialName, resolvedMime, "DOWNLOAD_DIR_CREATE_FAILED")
        }
        val targetFile = uniqueTargetFile(root, initialName)
        return try {
            targetFile.writeBytes(bytes)
            BrowserDownloadRecord(
                downloadId = id,
                url = sourceUrl.take(320),
                fileName = targetFile.name,
                filePath = targetFile.canonicalPath,
                mimeType = resolvedMime,
                sizeBytes = bytes.size.toLong(),
                status = "completed",
            ).also { rec -> recordDownload(rec); notifyCompleted(rec) }
        } catch (err: Exception) {
            runCatching { targetFile.delete() }
            recordFailedDownload(sourceUrl, initialName, resolvedMime, err.message?.take(120) ?: "WRITE_FAILED")
        }
    }

    /** Records an already-written archive file (MHTML/PDF/Markdown) and publishes it to `onDownloadCompleted` / ArtifactBus. */
    fun recordSavedFile(file: File, sourceUrl: String, mimeType: String): BrowserDownloadRecord {
        val canonical = file.canonicalFile
        val record = BrowserDownloadRecord(
            downloadId = newDownloadId(),
            url = sourceUrl.take(320),
            fileName = canonical.name,
            filePath = canonical.path,
            mimeType = mimeType,
            sizeBytes = canonical.length(),
            status = "completed",
        )
        recordDownload(record)
        notifyCompleted(record)
        return record
    }

    internal fun allocateUniqueFile(root: File, fileName: String): File = uniqueTargetFile(root, fileName)

    fun captureDownloadSync(
        url: String, userAgent: String? = null, contentDisposition: String? = null,
        mimeType: String? = null, contentLength: Long = -1L, fallbackRootDir: File? = null,
        cookieProvider: (String) -> String? = { null },
    ): BrowserDownloadRecord {
        val id = newDownloadId()
        val root = downloadRootDir ?: fallbackRootDir
        val initialName = sanitizeFileName(extractDispositionFileName(contentDisposition), url, mimeType)
        val resolvedMime = mimeType?.trim()?.takeIf(String::isNotBlank) ?: guessMimeType(initialName)
        fun fail(reason: String) = BrowserDownloadRecord(
            id, url.take(320), initialName, "", resolvedMime, 0L, "failed", reason,
        ).also { rec -> recordDownload(rec); runCatching { onUserDownloadEvent.get()?.invoke(rec) } }

        val trimmedUrl = url.trim()
        val parsed = runCatching { URI(trimmedUrl) }.getOrNull() ?: return fail("UNSUPPORTED_SCHEME")
        val scheme = parsed.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return fail("UNSUPPORTED_SCHEME")
        if (BrowserCookieIsolation.isForbiddenMainBrowserUrl(trimmedUrl)) return fail("FORBIDDEN_HOST")
        if (contentLength > maxDownloadBytes) return fail("DOWNLOAD_TOO_LARGE")
        if (root == null) return fail("DOWNLOAD_DIR_UNAVAILABLE")
        if (!root.exists() && !root.mkdirs()) return fail("DOWNLOAD_DIR_CREATE_FAILED")

        val targetFile = uniqueTargetFile(root, initialName)
        val tempFile = File(root, ".${targetFile.name}.part")
        return try {
            val origin = originOf(parsed)
            var currentUri = parsed
            var connection: HttpURLConnection? = null
            var redirects = 0
            while (true) {
                val conn = (URL(currentUri.toString()).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false; connectTimeout = CONNECT_TIMEOUT_MS; readTimeout = READ_TIMEOUT_MS
                    requestMethod = "GET"
                    userAgent?.takeIf(String::isNotBlank)?.let { setRequestProperty("User-Agent", it) }
                    if (originOf(currentUri) == origin) {
                        cookieProvider(currentUri.toString())?.takeIf(String::isNotBlank)?.let { setRequestProperty("Cookie", it) }
                    }
                }
                val code = conn.responseCode
                if (code in 300..399 && redirects < MAX_REDIRECTS) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (loc.isNullOrBlank()) throw IOException("REDIRECT_WITHOUT_LOCATION")
                    val next = currentUri.resolve(loc)
                    if (next.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https")) throw SecurityException("UNSUPPORTED_SCHEME")
                    if (BrowserCookieIsolation.isForbiddenMainBrowserUrl(next.toString())) throw SecurityException("FORBIDDEN_HOST")
                    currentUri = next; redirects++; continue
                }
                if (code !in 200..299) { conn.disconnect(); return fail("HTTP_$code") }
                connection = conn; break
            }
            val activeConn = connection
            var totalBytes = 0L
            try {
                activeConn.inputStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            totalBytes += read
                            if (totalBytes > maxDownloadBytes) throw IOException("DOWNLOAD_TOO_LARGE")
                            output.write(buffer, 0, read)
                        }
                    }
                }
            } finally { activeConn.disconnect() }
            if (!tempFile.renameTo(targetFile)) { tempFile.copyTo(targetFile, overwrite = true); tempFile.delete() }
            val finalMime = activeConn.contentType?.substringBefore(';')?.trim()?.takeIf(String::isNotBlank) ?: resolvedMime
            BrowserDownloadRecord(id, trimmedUrl.take(320), targetFile.name, targetFile.canonicalPath, finalMime, totalBytes, "completed")
                .also { rec -> recordDownload(rec); notifyCompleted(rec) }
        } catch (failure: Exception) {
            tempFile.delete()
            fail(failure.message?.take(120) ?: failure.javaClass.simpleName)
        }
    }

    fun recordDownload(record: BrowserDownloadRecord) = synchronized(lock) {
        if (downloadRecords.size >= MAX_DOWNLOAD_RECORDS) downloadRecords.removeFirst()
        downloadRecords.addLast(record)
    }

    fun snapshotDownloads(limit: Int = 50): List<BrowserDownloadRecord> = synchronized(lock) {
        val bounded = limit.coerceIn(1, MAX_DOWNLOAD_RECORDS)
        if (downloadRecords.size > bounded) downloadRecords.takeLast(bounded) else downloadRecords.toList()
    }

    fun downloadsToJson(limit: Int = 50): JSONArray =
        JSONArray().apply { snapshotDownloads(limit).forEach { put(it.toJson()) } }

    fun clearDownloads() = synchronized(lock) { downloadRecords.clear() }

    internal fun preparePreviewUrl(args: JSONObject, resolver: BrowserLocalPreviewResolver?, tab: BrowserTabState): String {
        if (resolver == null) throw BrowserSessionFailure("LOCAL_PREVIEW_UNAVAILABLE", "当前环境未开放工作区本地文件预览")
        val rawPath = args.optString("path").trim().ifBlank { throw BrowserSessionFailure("INVALID_ARGUMENT", "preview_file 缺少 path") }
        val split = BrowserLocalPreviewPolicy.splitBaseAndEntry(rawPath)
            ?: throw BrowserSessionFailure("INVALID_ARGUMENT", "预览路径非法：$rawPath")
        val entry = resolver(rawPath) ?: throw BrowserSessionFailure("PREVIEW_FILE_NOT_FOUND", "找不到或无权预览工作区文件：$rawPath")
        if (entry.bytes.isEmpty()) throw BrowserSessionFailure("PREVIEW_FILE_EMPTY", "目标预览文件为空：$rawPath")
        val token = UUID.randomUUID().toString().replace("-", "")
        tab.activeLocalPreviewResolver = resolver; tab.activePreviewToken = token; tab.activePreviewBaseDir = split.first
        return "${BrowserLocalPreviewPolicy.PREVIEW_ORIGIN}/$token/${split.second}"
    }

    internal fun executeUpload(
        args: JSONObject,
        evaluate: (String) -> JSONObject,
        waitAfterClick: () -> Unit,
    ): JSONObject {
        val ref = BrowserDomInspectScripts.parseRef(args)
        val selector = BrowserDomInspectScripts.parseSelector(args, required = ref == null)
        val targetLabel = ref ?: selector.orEmpty()
        val rawPath = args.optString("path").trim()
        if (rawPath.isEmpty()) throw BrowserSessionFailure("INVALID_ARGUMENT", "upload_file 缺少 path")
        val file = resolveAuthorizedUploadFile(rawPath).getOrElse { err ->
            val code = if (err is SecurityException) "UPLOAD_PATH_FORBIDDEN" else (err.message ?: "UPLOAD_PATH_INVALID")
            throw BrowserSessionFailure(code, if (code == "UPLOAD_PATH_FORBIDDEN") "上传路径超出授权工作区范围" else "上传文件无效：$rawPath")
        }
        val mimeType = guessMimeType(file.name)
        if (file.length() <= MAX_INLINE_UPLOAD_BYTES) {
            clearArmedUpload()
            val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
            val res = evaluate(BrowserDomInspectScripts.injectFileIntoInput(selector, file.name, mimeType, b64, ref = ref))
            if (res.optInt("file_count", 0) <= 0) {
                throw BrowserSessionFailure("UPLOAD_NOT_CONSUMED", "文件未能注入目标上传控件：$targetLabel")
            }
            return res.put("method", "data_transfer").put("consumed", true)
        }
        // 4MB–16MB files: try FileProvider content:// URI via FileChooser and verify actual consumption;
        // always clear any unconsumed armed upload in finally, then safely fall back to chunked DataTransfer.
        val contentUri = runCatching { uploadUriProvider?.invoke(file) }.getOrNull()
            ?.takeIf { it.scheme.equals("content", ignoreCase = true) }
        if (contentUri != null) {
            val token = armFileChooserUploadWithToken(arrayOf(contentUri))
            try {
                val clickRes = evaluate(BrowserDomScripts.click(selector, null, null, ref = ref))
                waitAfterClick()
                if (wasArmedUploadConsumed(token)) {
                    return clickRes
                        .put("file_name", file.name)
                        .put("mime_type", mimeType)
                        .put("size_bytes", file.length())
                        .put("method", "file_chooser")
                        .put("consumed", true)
                }
            } finally {
                clearArmedUpload(token)
            }
        }
        return executeChunkedDataTransferUpload(ref, selector, file, mimeType, evaluate)
    }

    private fun executeChunkedDataTransferUpload(
        ref: String?,
        selector: String?,
        file: File,
        mimeType: String,
        evaluate: (String) -> JSONObject,
    ): JSONObject {
        val uploadId = "up_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val targetLabel = ref ?: selector.orEmpty()
        var staged = false
        return try {
            evaluate(BrowserDomInspectScripts.beginChunkedUpload(uploadId, selector, ref = ref))
            staged = true
            val buffer = ByteArray(UPLOAD_CHUNK_BYTES)
            file.inputStream().buffered().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    val chunk = if (read == buffer.size) buffer else buffer.copyOf(read)
                    val b64 = Base64.encodeToString(chunk, Base64.NO_WRAP)
                    evaluate(BrowserDomInspectScripts.appendUploadChunk(uploadId, b64))
                }
            }
            val commitRes = evaluate(BrowserDomInspectScripts.commitChunkedUpload(uploadId, selector, file.name, mimeType, ref = ref))
            staged = false
            val fileCount = commitRes.optInt("file_count", 0)
            val injectedBytes = commitRes.optLong("size_bytes", -1L)
            if (fileCount <= 0 || (injectedBytes >= 0L && injectedBytes != file.length())) {
                throw BrowserSessionFailure("UPLOAD_NOT_CONSUMED", "大文件未成功写入目标上传控件：$targetLabel")
            }
            commitRes.put("method", "chunked_data_transfer").put("consumed", true)
        } catch (failure: BrowserSessionFailure) {
            if (staged) runCatching { evaluate(BrowserDomInspectScripts.abortChunkedUpload(uploadId)) }
            throw if (failure.code == "UPLOAD_NOT_CONSUMED") failure else BrowserSessionFailure(
                "UPLOAD_NOT_CONSUMED",
                "文件选择器未消费上传请求且分块注入失败：${failure.message}",
            )
        } catch (failure: Throwable) {
            if (staged) runCatching { evaluate(BrowserDomInspectScripts.abortChunkedUpload(uploadId)) }
            throw BrowserSessionFailure(
                "UPLOAD_NOT_CONSUMED",
                "文件选择器未消费上传请求且分块注入失败：${failure.message ?: failure.javaClass.simpleName}",
            )
        }
    }

    fun sanitizeFileName(suggested: String?, url: String, mimeType: String?): String {
        val urlSegment = runCatching { URI(url).path?.trimEnd('/')?.substringAfterLast('/') }.getOrNull()
        val raw = suggested?.takeIf(String::isNotBlank) ?: urlSegment?.takeIf(String::isNotBlank) ?: "download"
        val cleaned = raw.replace('\\', '/').substringAfterLast('/')
            .filterNot(Char::isISOControl).replace("..", "_")
            .replace(Regex("""[^A-Za-z0-9._\-\u4E00-\u9FFF ]"""), "_")
            .replace(Regex("""\s+"""), "_").trim('.', '_', ' ').take(MAX_FILENAME_CHARS)
        val base = cleaned.ifEmpty { "download_${System.currentTimeMillis()}" }
        if ('.' in base) return base
        val ext = extensionForMime(mimeType)
        return if (ext != null) "$base.$ext" else base
    }

    fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isEmpty()) return "application/octet-stream"
        FALLBACK_MIME_TYPES[ext]?.let { return it }
        return runCatching { MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) }.getOrNull()
            ?: "application/octet-stream"
    }

    internal fun extractDispositionFileName(disposition: String?): String? {
        if (disposition.isNullOrBlank()) return null
        Regex("""filename\*\s*=\s*UTF-8''([^;]+)""", RegexOption.IGNORE_CASE).find(disposition)?.let { m ->
            return runCatching { URLDecoder.decode(m.groupValues[1].trim(), "UTF-8") }.getOrNull()
        }
        Regex("""filename\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE).find(disposition)?.let { return it.groupValues[1].trim() }
        return Regex("""filename\s*=\s*([^;]+)""", RegexOption.IGNORE_CASE).find(disposition)?.groupValues?.get(1)?.trim()?.trim('"')
    }

    private fun recordFailedDownload(url: String, fileName: String?, mimeType: String?, reason: String): BrowserDownloadRecord {
        val resolvedMime = mimeType?.trim()?.takeIf(String::isNotBlank) ?: "application/octet-stream"
        val cleanName = sanitizeFileName(fileName, url, resolvedMime)
        return BrowserDownloadRecord(newDownloadId(), url.take(320), cleanName, "", resolvedMime, 0L, "failed", reason)
            .also { rec -> recordDownload(rec); runCatching { onUserDownloadEvent.get()?.invoke(rec) } }
    }

    private fun notifyCompleted(record: BrowserDownloadRecord) {
        runCatching { onDownloadCompleted?.invoke(record) }
        runCatching { onUserDownloadEvent.get()?.invoke(record) }
    }

    private fun newDownloadId(): String = "dl_${UUID.randomUUID().toString().replace("-", "").take(12)}"

    private fun extensionForMime(mimeType: String?): String? {
        val clean = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (clean.isEmpty()) return null
        FALLBACK_MIME_TYPES.entries.firstOrNull { it.value == clean }?.let { return it.key }
        return runCatching { MimeTypeMap.getSingleton().getExtensionFromMimeType(clean) }.getOrNull()
    }

    private fun uniqueTargetFile(root: File, fileName: String): File {
        var candidate = File(root, fileName)
        if (!candidate.exists()) return candidate
        val dot = fileName.lastIndexOf('.')
        val stem = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        for (suffix in 1..999) {
            candidate = File(root, "${stem}_$suffix$ext")
            if (!candidate.exists()) return candidate
        }
        return File(root, "${stem}_${System.currentTimeMillis()}$ext")
    }

    private fun originOf(uri: URI): String {
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        val port = when { uri.port > 0 -> uri.port; scheme == "https" -> 443; scheme == "http" -> 80; else -> -1 }
        return "$scheme://${uri.host?.lowercase(Locale.ROOT).orEmpty()}:$port"
    }

    companion object {
        const val DEFAULT_MAX_DOWNLOAD_BYTES = 32L * 1024L * 1024L
        @Volatile var configuredMaxDownloadBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES
        const val DEFAULT_MAX_UPLOAD_BYTES = 16L * 1024L * 1024L
        const val MAX_BLOB_DOWNLOAD_BYTES = 16L * 1024L * 1024L
        const val MAX_INLINE_UPLOAD_BYTES = 4L * 1024L * 1024L
        private const val UPLOAD_CHUNK_BYTES = 768 * 1024
        private const val DEFAULT_ARMED_UPLOAD_TTL_MS = 15_000L
        private const val MAX_DOWNLOAD_RECORDS = 100
        private const val MAX_FILENAME_CHARS = 120
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 20_000
        private const val MAX_REDIRECTS = 5

        private val FALLBACK_MIME_TYPES = mapOf(
            "txt" to "text/plain", "html" to "text/html", "htm" to "text/html", "css" to "text/css",
            "js" to "application/javascript", "json" to "application/json", "csv" to "text/csv",
            "xml" to "application/xml", "pdf" to "application/pdf", "png" to "image/png",
            "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "webp" to "image/webp", "svg" to "image/svg+xml",
            "zip" to "application/zip", "gz" to "application/gzip", "mp3" to "audio/mpeg", "mp4" to "video/mp4",
            "md" to "text/markdown", "mht" to "multipart/related",
        )
    }
}
