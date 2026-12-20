package io.github.mangi.nexo.agent.browser

import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.flow.update
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Three-tier favicon pipeline for Nexo's in-app browser:
 * 1. Live WebView `onReceivedIcon` capture persisted into memory LRU + local PNG disk cache.
 * 2. Async multi-source fetcher (`/favicon.ico` -> `favicon.im` -> DuckDuckGo icon proxy) resilient in CN & global networks.
 * 3. The host displays a local brand badge when a bitmap is unavailable.
 */
object BrowserFaviconStore {
    private const val CACHE_DIR = "browser/favicons"
    private const val DISK_TTL_MS = 14L * 24L * 60L * 60L * 1000L
    private const val FAIL_COOLDOWN_MS = 10L * 60L * 1000L
    private const val MAX_ICON_PX = 128
    private const val MAX_DOWNLOAD_BYTES = 256 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val memoryCache = LruCache<String, Bitmap>(96)
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val failedAtMs = ConcurrentHashMap<String, Long>()
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    @Volatile private var transport: Lazy<OkHttpClient>? = null

    fun bindTransport(source: () -> OkHttpClient) {
        transport = lazy {
            source().newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        }
    }

    fun normalizeHost(urlOrHost: String): String {
        val raw = urlOrHost.trim()
        if (raw.isEmpty()) return ""
        val parsed = runCatching { Uri.parse(raw).host }.getOrNull()
        val host = (parsed?.takeIf { it.isNotBlank() } ?: raw)
            .substringBefore('/')
            .substringBefore(':')
            .trim()
            .lowercase()
        return host
    }

    fun peek(urlOrHost: String): Bitmap? {
        val host = normalizeHost(urlOrHost)
        if (host.isEmpty()) return null
        val direct = memoryCache.get(host)
        if (direct != null && !direct.isRecycled) return direct
        val bare = host.removePrefix("www.")
        if (bare != host) {
            val alt = memoryCache.get(bare)
            if (alt != null && !alt.isRecycled) return alt
        }
        return null
    }

    internal fun saveFromWebView(context: Context, url: String, host: String, bitmap: Bitmap) {
        val normHost = normalizeHost(host.ifBlank { url })
        if (normHost.isEmpty() || bitmap.isRecycled || bitmap.width < 8 || bitmap.height < 8) return
        val copy = runCatching { scaleToCap(bitmap) }.getOrNull() ?: return
        memoryCache.put(normHost, copy)
        val bare = normHost.removePrefix("www.")
        if (bare != normHost) memoryCache.put(bare, copy)
        failedAtMs.remove(normHost)
        bumpRevision()
        val appContext = context.applicationContext
        scope.launch {
            writeDiskCache(appContext, normHost, copy)
        }
    }

    fun ensureLoaded(context: Context, urlOrHost: String) {
        val host = normalizeHost(urlOrHost)
        if (host.isEmpty() || host == "localhost" || host == "127.0.0.1") return
        if (peek(host) != null) return
        val lastFail = failedAtMs[host]
        if (lastFail != null && System.currentTimeMillis() - lastFail < FAIL_COOLDOWN_MS) return
        if (!inFlight.add(host)) return
        val appContext = context.applicationContext
        scope.launch {
            try {
                // 1. Check disk cache first
                val diskBmp = readDiskCache(appContext, host)
                if (diskBmp != null) {
                    memoryCache.put(host, diskBmp)
                    val bare = host.removePrefix("www.")
                    if (bare != host) memoryCache.put(bare, diskBmp)
                    bumpRevision()
                    return@launch
                }
                // 2. Fetch over network with multi-source fallback
                val fetched = fetchFaviconBitmap(host)
                if (fetched != null) {
                    val normalized = scaleToCap(fetched)
                    memoryCache.put(host, normalized)
                    val bare = host.removePrefix("www.")
                    if (bare != host) memoryCache.put(bare, normalized)
                    writeDiskCache(appContext, host, normalized)
                    failedAtMs.remove(host)
                    bumpRevision()
                } else {
                    failedAtMs[host] = System.currentTimeMillis()
                }
            } finally {
                inFlight.remove(host)
            }
        }
    }

    private fun fetchFaviconBitmap(host: String): Bitmap? {
        val bare = host.removePrefix("www.")
        val candidates = listOf(
            "https://$host/favicon.ico",
            "https://favicon.im/$bare?larger=true",
            "https://icons.duckduckgo.com/ip3/$bare.ico",
        )
        for (candidate in candidates) {
            val bmp = downloadBitmap(candidate)
            if (bmp != null && bmp.width >= 12 && bmp.height >= 12) {
                return bmp
            }
        }
        return null
    }

    private fun downloadBitmap(url: String): Bitmap? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
            )
            .header("Accept", "image/avif,image/webp,image/png,image/x-icon,image/*,*/*;q=0.5")
            .build()
        val httpClient = transport?.value ?: return null
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val contentType = resp.header("Content-Type").orEmpty().lowercase()
            if (contentType.contains("text/html") || contentType.contains("svg")) return@use null
            val body = resp.body ?: return@use null
            val bytes = body.source().use { src ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(4096)
                var total = 0
                while (true) {
                    val read = src.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_DOWNLOAD_BYTES) return@use null
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            } ?: return@use null
            if (bytes.size < 32) return@use null
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
    }.getOrNull()

    private fun scaleToCap(src: Bitmap): Bitmap {
        val maxSide = maxOf(src.width, src.height)
        if (maxSide <= MAX_ICON_PX) {
            return src.copy(Bitmap.Config.ARGB_8888, false) ?: src
        }
        val ratio = MAX_ICON_PX.toFloat() / maxSide.toFloat()
        val w = (src.width * ratio).toInt().coerceAtLeast(16)
        val h = (src.height * ratio).toInt().coerceAtLeast(16)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    private fun cacheFile(context: Context, host: String): File {
        val dir = File(context.filesDir, CACHE_DIR).apply { mkdirs() }
        val digest = MessageDigest.getInstance("SHA-256").digest(host.toByteArray())
        val key = digest.take(12).joinToString("") { "%02x".format(it) }
        return File(dir, "$key.png")
    }

    private fun readDiskCache(context: Context, host: String): Bitmap? = runCatching {
        val file = cacheFile(context, host)
        if (!file.isFile) return@runCatching null
        if (System.currentTimeMillis() - file.lastModified() > DISK_TTL_MS) {
            file.delete()
            return@runCatching null
        }
        BitmapFactory.decodeFile(file.absolutePath)
    }.getOrNull()

    private fun writeDiskCache(context: Context, host: String, bitmap: Bitmap) {
        runCatching {
            val file = cacheFile(context, host)
            val tmp = File.createTempFile("icon-", ".tmp", file.parentFile)
            try {
                FileOutputStream(tmp).use { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 92, out)) return
                }
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                tmp.delete()
            }
        }
    }

    private fun bumpRevision() {
        _revision.update { it + 1 }
    }
}
