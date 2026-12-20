package io.github.mangi.nexo.ui.screens.browser

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.runtime.getValue
import io.github.mangi.nexo.agent.browser.BrowserFaviconStore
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
import kotlin.math.absoluteValue
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class BrowserSiteBrandSpec(
    val accent: Color,
    val label: String,
)

private object BrowserBrandStyles {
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

    internal fun brandSpecFor(url: String, title: String): BrowserSiteBrandSpec {
        val host = BrowserFaviconStore.normalizeHost(url)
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
    val brand = remember(url, title) { BrowserBrandStyles.brandSpecFor(url, title) }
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
            NexoSingleLineText(
                text = brand.label,
                style = MiuixTheme.textStyles.body2.copy(
                    fontSize = fontSize,
                    fontWeight = FontWeight.Bold,
                    lineHeight = fontSize,
                ),
                color = if (dark) brand.accent.copy(alpha = 0.95f) else brand.accent,
            )
        }
    }
}
