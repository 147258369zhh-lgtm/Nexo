package io.github.mangi.nexo.ui.screens.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.ui.components.smoothShape
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.absoluteValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class BrowserSiteBrandSpec(
    val accent: Color,
    val label: String,
)

/**
 * Three-tier favicon pipeline for Nexo's in-app browser:
 * 1. Live WebView `onReceivedIcon` capture persisted into memory LRU + local PNG disk cache.
 * 2. Async multi-source fetcher (`/favicon.ico` -> `favicon.im` -> DuckDuckGo icon proxy) resilient in CN & global networks.
 * 3. Curated brand color + crisp monogram fallback so tiles never render broken/empty icons.
 */
internal object BrowserFaviconStore {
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

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val fallbackPalette = listOf(
        Color(0xFF3B82F6),
        Color(0xFF0EA5E9),
        Color(0xFF6366F1),
        Color(0xFF10B981),
        Color(0xFFF59E0B),
        Color(0xFFEC4899),
        Color(0xFF8B5CF6),
        Color(0xFF14B8A6),
    )

    private val brandSpecs: List<Pair<String, BrowserSiteBrandSpec>> = listOf(
        "baidu.com" to BrowserSiteBrandSpec(Color(0xFF2932E1), "百"),
        "bing.com" to BrowserSiteBrandSpec(Color(0xFF00809D), "B"),
        "github.com" to BrowserSiteBrandSpec(Color(0xFF24292F), "GH"),
        "zhihu.com" to BrowserSiteBrandSpec(Color(0xFF0066FF), "知"),
        "bilibili.com" to BrowserSiteBrandSpec(Color(0xFFFB7299), "B"),
        "wikipedia.org" to BrowserSiteBrandSpec(Color(0xFF4B5563), "W"),
        "deepseek.com" to BrowserSiteBrandSpec(Color(0xFF4D6BFE), "DS"),
        "ycombinator.com" to BrowserSiteBrandSpec(Color(0xFFFF6600), "Y"),
        "google.com" to BrowserSiteBrandSpec(Color(0xFF4285F4), "G"),
        "sogou.com" to BrowserSiteBrandSpec(Color(0xFFFF5943), "搜"),
        "duckduckgo.com" to BrowserSiteBrandSpec(Color(0xFFDE5833), "D"),
        "youtube.com" to BrowserSiteBrandSpec(Color(0xFFFF0000), "YT"),
        "weibo.com" to BrowserSiteBrandSpec(Color(0xFFE6162D), "微"),
        "xiaohongshu.com" to BrowserSiteBrandSpec(Color(0xFFFF2442), "红"),
        "taobao.com" to BrowserSiteBrandSpec(Color(0xFFFF5000), "淘"),
        "jd.com" to BrowserSiteBrandSpec(Color(0xFFE1251B), "京"),
        "douban.com" to BrowserSiteBrandSpec(Color(0xFF007722), "豆"),
        "v2ex.com" to BrowserSiteBrandSpec(Color(0xFF374151), "V2"),
        "openai.com" to BrowserSiteBrandSpec(Color(0xFF10A37F), "AI"),
        "chatgpt.com" to BrowserSiteBrandSpec(Color(0xFF10A37F), "AI"),
        "claude.ai" to BrowserSiteBrandSpec(Color(0xFFD97757), "C"),
        "huggingface.co" to BrowserSiteBrandSpec(Color(0xFFF59E0B), "HF"),
        "stackoverflow.com" to BrowserSiteBrandSpec(Color(0xFFF48024), "SO"),
        "reddit.com" to BrowserSiteBrandSpec(Color(0xFFFF4500), "R"),
        "x.com" to BrowserSiteBrandSpec(Color(0xFF111827), "X"),
        "twitter.com" to BrowserSiteBrandSpec(Color(0xFF1DA1F2), "X"),
        "notion.so" to BrowserSiteBrandSpec(Color(0xFF1F2937), "N"),
    )

    internal fun normalizeHost(urlOrHost: String): String {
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

    internal fun brandSpecFor(url: String, title: String): BrowserSiteBrandSpec {
        val host = normalizeHost(url)
        val bare = host.removePrefix("www.")
        brandSpecs.firstOrNull { (domain, _) ->
            bare == domain || bare.endsWith(".$domain")
        }?.let { return it.second }
        val accent = fallbackPalette[(bare.ifBlank { url }).hashCode().absoluteValue % fallbackPalette.size]
        val letter = title.trim().firstOrNull()?.uppercaseChar()?.toString()
            ?: bare.firstOrNull()?.uppercaseChar()?.toString()
            ?: "W"
        return BrowserSiteBrandSpec(accent = accent, label = letter)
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

    fun saveFromWebView(context: Context, url: String, host: String, bitmap: Bitmap) {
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
            val tmp = File(file.parentFile, "${file.name}.tmp")
            FileOutputStream(tmp).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 92, out)
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun bumpRevision() {
        _revision.value = _revision.value + 1
    }
}

/**
 * Displays a crisp website favicon (real cached/fetched bitmap with brand badge fallback).
 * When [tileStyle] is true, wraps the icon in a subtle surface container suitable for Start Page speed-dial tiles.
 */
@Composable
internal fun BrowserSiteFavicon(
    url: String,
    title: String = "",
    size: Dp = 24.dp,
    cornerRadius: Dp = 7.dp,
    tileStyle: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val rev by BrowserFaviconStore.revision.collectAsState()
    LaunchedEffect(url) {
        BrowserFaviconStore.ensureLoaded(context, url)
    }
    val bitmap = remember(url, rev) { BrowserFaviconStore.peek(url) }
    val brand = remember(url, title) { BrowserFaviconStore.brandSpecFor(url, title) }
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.42f
    val shape = remember(cornerRadius) { smoothShape(cornerRadius) }

    if (bitmap != null && !bitmap.isRecycled) {
        val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
        if (tileStyle) {
            // Subtle crisp backing ensures dark-ink transparent logos (e.g., GitHub) stay legible in dark themes.
            val tileBg = if (dark) Color.White.copy(alpha = 0.92f) else Color.White
            val tileBorder = MiuixTheme.colorScheme.outline.copy(alpha = if (dark) 0.18f else 0.12f)
            Box(
                modifier = modifier
                    .size(size)
                    .clip(shape)
                    .background(tileBg, shape)
                    .border(0.5.dp, tileBorder, shape)
                    .padding((size.value * 0.18f).dp),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = imageBitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().clip(smoothShape((cornerRadius.value * 0.45f).dp)),
                )
            }
        } else {
            val inlineBg = if (dark) Color.White.copy(alpha = 0.88f) else Color.Transparent
            Box(
                modifier = modifier
                    .size(size)
                    .clip(shape)
                    .background(inlineBg, shape),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = imageBitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().padding(if (dark) 1.5.dp else 0.dp),
                )
            }
        }
    } else {
        val fontSize = when {
            size >= 40.dp -> if (brand.label.length > 1) 14.sp else 17.sp
            size >= 24.dp -> if (brand.label.length > 1) 10.sp else 12.sp
            else -> 8.5.sp
        }
        Box(
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(brand.accent.copy(alpha = if (dark) 0.24f else 0.14f), shape)
                .border(0.5.dp, brand.accent.copy(alpha = if (dark) 0.34f else 0.20f), shape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = brand.label,
                style = MiuixTheme.textStyles.body2.copy(
                    fontSize = fontSize,
                    fontWeight = FontWeight.Bold,
                    lineHeight = fontSize,
                ),
                color = if (dark) brand.accent.copy(alpha = 0.95f) else brand.accent,
                maxLines = 1,
            )
        }
    }
}
