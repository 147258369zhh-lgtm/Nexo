package io.github.zhh_lgtm.nexo.ui.foundation

import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun acceptMarqueePress(active: Boolean, clipped: Boolean) = active || clipped

internal fun marqueeIterations(active: Boolean, interacting: Boolean, awake: Boolean): Int =
    if (awake && (active || interacting)) 2 else 0

@Composable
fun NexoSingleLineText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    style: TextStyle = MiuixTheme.textStyles.body1,
    active: Boolean = false,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight? = null,
    textAlign: TextAlign? = null,
    fontStyle: androidx.compose.ui.text.font.FontStyle? = null,
    fontFamily: androidx.compose.ui.text.font.FontFamily? = null,
    textDecoration: androidx.compose.ui.text.style.TextDecoration? = null,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    lineHeight: TextUnit = TextUnit.Unspecified,
    staticOverflow: TextOverflow = TextOverflow.Ellipsis,
) {
    var held by remember(text) { mutableStateOf(false) }
    var focused by remember(text) { mutableStateOf(false) }
    var viewport by remember { mutableIntStateOf(0) }
    var contentWidth by remember(text) { mutableIntStateOf(0) }
    var clipped by remember(text) { mutableStateOf(false) }
    val interacting = held || focused
    val iterations = marqueeIterations(active, interacting, (active || interacting) && nexoRenderingActive())
    val moving = iterations > 0
    val overflow = if (moving) viewport > 0 && contentWidth > viewport else clipped
    // Observe the press without intercepting selection or the row's own click.
    val input = if (!acceptMarqueePress(active, clipped)) modifier else modifier
        .onFocusChanged { focused = it.isFocused }.focusable(enabled = overflow || focused)
        .pointerInput(text) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                held = true
                try {
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                    } while (event.changes.any { it.pressed })
                } finally {
                    held = false
                }
            }
        }
    val motion = if (moving) {
        Modifier.onSizeChanged { viewport = it.width }
            .then(if (overflow) Modifier.fadeMarqueeEdges() else Modifier)
            .basicMarquee(iterations = iterations, initialDelayMillis = if (interacting) 0 else 2000, velocity = 30.dp)
            .onSizeChanged { contentWidth = it.width }
    } else Modifier
    Text(
        text = text, modifier = input.then(motion), color = color,
        // Keep identical row metrics when Latin and CJK glyphs use different fallback fonts.
        style = style.copy(lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)),
        fontSize = fontSize, fontWeight = fontWeight, textAlign = textAlign,
        fontStyle = fontStyle, fontFamily = fontFamily, textDecoration = textDecoration,
        letterSpacing = letterSpacing, lineHeight = lineHeight,
        maxLines = 1, softWrap = false, overflow = if (moving) TextOverflow.Clip else staticOverflow,
        onTextLayout = { if (!moving) clipped = it.hasVisualOverflow || (it.lineCount > 0 && it.isLineEllipsized(0)) },
    )
}

private fun Modifier.fadeMarqueeEdges() = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithCache {
        val end = (9.dp.toPx() / size.width.coerceAtLeast(1f)).coerceAtMost(.24f)
        val brush = Brush.horizontalGradient(
            0f to Color.Transparent, end to Color.Black, 1f - end to Color.Black, 1f to Color.Transparent,
        )
        onDrawWithContent {
            drawContent()
            drawRect(brush, blendMode = BlendMode.DstIn)
        }
    }

@Composable
fun NexoNumberColumn(
    text: String,
    modifier: Modifier = Modifier,
    width: Dp = 96.dp,
    color: Color = Color.Unspecified,
    style: TextStyle = MiuixTheme.textStyles.body2,
) {
    NexoSingleLineText(text, modifier.width(width), color,
        style.copy(fontFeatureSettings = "tnum"), textAlign = TextAlign.End)
}
