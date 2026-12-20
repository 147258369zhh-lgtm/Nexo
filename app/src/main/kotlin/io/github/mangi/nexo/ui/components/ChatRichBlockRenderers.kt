package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextGeometricTransform
import androidx.compose.ui.unit.*
import io.github.mangi.nexo.ui.markdown.MarkdownImage
import io.github.mangi.nexo.ui.markdown.MarkdownImageBlock
import io.github.mangi.nexo.ui.model.AgentMessageUi
import io.github.mangi.nexo.ui.screens.artwork.NexoWebArtworkActivity
import java.util.Locale
import kotlinx.coroutines.*
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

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
    NexoSingleLineText(
        text = label,
        style = MiuixTheme.textStyles.footnote2.copy(
            fontSize = 10.5.sp,
            fontFamily = FontFamily.SansSerif,
            fontFeatureSettings = "tnum",
            letterSpacing = (-0.3).sp,
            textGeometricTransform = TextGeometricTransform(scaleX = 0.85f),
        ),
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.68f),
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
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MiuixTheme.colorScheme
    val palette = artworkPalette()
    val conversation = io.github.mangi.nexo.ui.screens.control.LocalRunInputChatId.current
    var error by remember(code, kind) { mutableStateOf<String?>(null) }
    Column(modifier) {
        io.github.zhh_lgtm.nexo.ui.chat.ChatArtworkCard(
            type = kind.title,
            title = remember(code, kind) {
                if (kind == ChatRichBlockKind.HTML) {
                    org.jsoup.Jsoup.parse(code).title().trim().ifBlank { kind.title }
                } else kind.title
            },
            onOpen = {
                scope.launch {
                    try {
                        val id = conversation?.let {
                            io.github.mangi.nexo.data.repository.ChatArtifactVersions.match(context, it, code, language)
                        }
                        if (id != null) NexoWebArtworkActivity.openArtifact(context, id, palette)
                        else NexoWebArtworkActivity.openSource(context, artworkHtml(kind, code, language, palette), "html")
                        error = null
                    } catch (c: CancellationException) {
                        throw c
                    } catch (e: Exception) {
                        error = e.message ?: "作品暂不可打开"
                    }
                }
            },
        )
        error?.let { Text(it, Modifier.padding(top = 4.dp), style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary) }
    }
}

internal data class ArtworkPalette(val dark: Boolean, val primary: String, val text: String, val surface: String)

@Composable
internal fun artworkPalette(): ArtworkPalette {
    val colors = MiuixTheme.colorScheme
    return remember(colors.background, colors.primary, colors.onSurface, colors.surface) {
        ArtworkPalette(colors.background.luminance() < .5f,
            colorToHex(colors.primary), colorToHex(colors.onSurface), colorToHex(colors.surface))
    }
}

internal fun artworkHtml(
    kind: ChatRichBlockKind,
    code: String,
    language: String?,
    colors: ArtworkPalette,
): String {
    val html = buildRichPreviewHtml(kind, code, colors.dark, colors.primary, colors.text, colors.surface, language)
    return if (kind != ChatRichBlockKind.MERMAID) html else html
        .replace("script-src 'self'", "script-src https://nexo-weblibs.invalid")
        .replace("src=\"/mermaid/", "src=\"https://nexo-weblibs.invalid/mermaid/")
}

private fun colorToHex(color: Color): String {
    val r = (color.red * 255).toInt().coerceIn(0, 255)
    val g = (color.green * 255).toInt().coerceIn(0, 255)
    val b = (color.blue * 255).toInt().coerceIn(0, 255)
    return String.format(Locale.US, "#%02X%02X%02X", r, g, b)
}
