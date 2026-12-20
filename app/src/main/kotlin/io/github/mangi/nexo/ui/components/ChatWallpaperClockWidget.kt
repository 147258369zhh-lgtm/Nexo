package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal enum class WallpaperClockStyle(val id: String) {
    DIGITAL_MINIMAL("DIGITAL_MINIMAL"),
    FLIP_CARD("FLIP_CARD"),
    ANALOG_MINIMAL("ANALOG_MINIMAL"),
}

internal enum class WallpaperClockPosition(val id: String) {
    EMPTY_CENTER("EMPTY_CENTER"),
    TOP_CENTER("TOP_CENTER"),
    TOP_RIGHT("TOP_RIGHT"),
}

internal data class WallpaperClockLayoutState(
    val visible: Boolean,
    val style: WallpaperClockStyle,
    val position: WallpaperClockPosition,
    val effectiveAlpha: Float,
    val scale: Float,
    val compact: Boolean,
)

internal fun normalizeWallpaperClockStyle(raw: String?): WallpaperClockStyle =
    when (raw?.trim()?.uppercase()) {
        "FLIP_CARD" -> WallpaperClockStyle.FLIP_CARD
        "ANALOG_MINIMAL" -> WallpaperClockStyle.ANALOG_MINIMAL
        else -> WallpaperClockStyle.DIGITAL_MINIMAL
    }

internal fun normalizeWallpaperClockPosition(raw: String?): WallpaperClockPosition =
    when (raw?.trim()?.uppercase()) {
        "TOP_CENTER" -> WallpaperClockPosition.TOP_CENTER
        "TOP_RIGHT" -> WallpaperClockPosition.TOP_RIGHT
        else -> WallpaperClockPosition.EMPTY_CENTER
    }

internal fun resolveWallpaperClockLayout(
    enabled: Boolean,
    styleRaw: String?,
    positionRaw: String?,
    opacity: Float,
    scale: Float,
    isConversationEmpty: Boolean,
): WallpaperClockLayoutState {
    val style = normalizeWallpaperClockStyle(styleRaw)
    val position = normalizeWallpaperClockPosition(positionRaw)
    val clampedOpacity = if (opacity.isFinite()) opacity.coerceIn(0.25f, 1.0f) else 0.85f
    val clampedScale = if (scale.isFinite()) scale.coerceIn(0.75f, 1.35f) else 1.0f
    val visible = enabled && (position != WallpaperClockPosition.EMPTY_CENTER || isConversationEmpty)
    val compact = position != WallpaperClockPosition.EMPTY_CENTER
    val effectiveAlpha = when {
        !visible -> 0f
        compact && !isConversationEmpty -> (clampedOpacity * 0.78f).coerceIn(0.18f, 1.0f)
        else -> clampedOpacity
    }
    return WallpaperClockLayoutState(visible, style, position, effectiveAlpha, clampedScale, compact)
}

internal fun formatWallpaperClockDate(calendar: Calendar, locale: Locale = Locale.getDefault()): String {
    if (locale.language.equals("zh", ignoreCase = true)) {
        val month = calendar.get(Calendar.MONTH) + 1
        val day = calendar.get(Calendar.DAY_OF_MONTH)
        val weekday = when (calendar.get(Calendar.DAY_OF_WEEK)) {
            Calendar.SUNDAY -> "周日"
            Calendar.MONDAY -> "周一"
            Calendar.TUESDAY -> "周二"
            Calendar.WEDNESDAY -> "周三"
            Calendar.THURSDAY -> "周四"
            Calendar.FRIDAY -> "周五"
            Calendar.SATURDAY -> "周六"
            else -> ""
        }
        return "${month}月${day}日 · $weekday"
    }
    return SimpleDateFormat("MMM d · EEE", locale).format(calendar.time)
}

/**
 * Minimalist non-interactive clock & date atmosphere overlay mounted inside [ChatWallpaperLayer].
 * Never attaches pointer consumers so chat scrolling and taps always pass straight through.
 */
@Composable
internal fun ChatWallpaperClockWidget(
    isConversationEmpty: Boolean,
    modifier: Modifier = Modifier,
    hasActiveWallpaper: Boolean = false,
    appearanceOverride: AppearanceSettings? = null,
) {
    val appearance = appearanceOverride ?: LocalAppearanceSettings.current
    if (!appearance.wallpaperClockEnabled) return
    val layout = remember(
        appearance.wallpaperClockEnabled,
        appearance.wallpaperClockStyle,
        appearance.wallpaperClockPosition,
        appearance.wallpaperClockOpacity,
        appearance.wallpaperClockScale,
        isConversationEmpty,
    ) {
        resolveWallpaperClockLayout(
            enabled = appearance.wallpaperClockEnabled,
            styleRaw = appearance.wallpaperClockStyle,
            positionRaw = appearance.wallpaperClockPosition,
            opacity = appearance.wallpaperClockOpacity,
            scale = appearance.wallpaperClockScale,
            isConversationEmpty = isConversationEmpty,
        )
    }

    val animatedAlphaState = animateFloatAsState(
        targetValue = layout.effectiveAlpha,
        animationSpec = tween(240),
        label = "wallpaper-clock-alpha",
    )
    val alignment = when (layout.position) {
        WallpaperClockPosition.EMPTY_CENTER -> BiasAlignment(0f, -0.54f)
        WallpaperClockPosition.TOP_CENTER -> Alignment.TopCenter
        WallpaperClockPosition.TOP_RIGHT -> Alignment.TopEnd
    }
    val containerPadding = when (layout.position) {
        WallpaperClockPosition.EMPTY_CENTER -> Modifier.padding(horizontal = 24.dp)
        WallpaperClockPosition.TOP_CENTER -> Modifier.padding(top = 14.dp, start = 16.dp, end = 16.dp)
        WallpaperClockPosition.TOP_RIGHT -> Modifier.padding(top = 14.dp, end = 16.dp)
    }

    Box(modifier = modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = layout.visible,
            enter = fadeIn(tween(260)) + scaleIn(tween(260), initialScale = 0.94f),
            exit = fadeOut(tween(200)) + scaleOut(tween(200), targetScale = 0.96f),
            modifier = Modifier
                .align(alignment)
                .then(containerPadding)
                .graphicsLayer { alpha = animatedAlphaState.value },
        ) {
            WallpaperClockTickerLeaf(
                layout = layout,
                hasActiveWallpaper = hasActiveWallpaper,
            )
        }
    }
}

/**
 * Isolated minute-ticking leaf composable: holds [nowMillis] locally so once-per-minute updates
 * only recompose this clock readout and never invalidate [ChatWallpaperLayer] or the chat list.
 */
@Composable
private fun WallpaperClockTickerLeaf(
    layout: WallpaperClockLayoutState,
    hasActiveWallpaper: Boolean,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val now = System.currentTimeMillis()
                nowMillis = now
                delay((60_000L - (now % 60_000L)).coerceIn(1_000L, 60_000L))
            }
        }
    }

    val cal = remember(nowMillis) { Calendar.getInstance().apply { timeInMillis = nowMillis } }
    val hour = cal.get(Calendar.HOUR_OF_DAY)
    val minute = cal.get(Calendar.MINUTE)
    val dateLine = remember(cal.get(Calendar.DAY_OF_YEAR), cal.get(Calendar.YEAR)) {
        formatWallpaperClockDate(cal)
    }
    val darkTheme = MiuixTheme.colorScheme.surface.luminance() < 0.42f
    val ink = if (darkTheme) Color.White.copy(alpha = 0.95f) else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.88f)
    val subInk = ink.copy(alpha = if (darkTheme) 0.74f else 0.66f)
    val shadow = remember(hasActiveWallpaper, darkTheme) {
        if (hasActiveWallpaper) {
            Shadow(
                color = if (darkTheme) Color.Black.copy(alpha = 0.42f) else Color.White.copy(alpha = 0.65f),
                offset = Offset(0f, 1.5f),
                blurRadius = 10f,
            )
        } else null
    }
    val effectiveScale = layout.scale * if (layout.compact) 0.74f else 1.0f
    val alignEnd = layout.position == WallpaperClockPosition.TOP_RIGHT

    when (layout.style) {
        WallpaperClockStyle.DIGITAL_MINIMAL ->
            DigitalMinimalClock(hour, minute, dateLine, effectiveScale, ink, subInk, shadow, alignEnd)
        WallpaperClockStyle.FLIP_CARD ->
            FlipCardClock(hour, minute, dateLine, effectiveScale, darkTheme, ink, subInk, alignEnd)
        WallpaperClockStyle.ANALOG_MINIMAL ->
            AnalogMinimalClock(hour, minute, dateLine, effectiveScale, darkTheme, ink, subInk, MiuixTheme.colorScheme.primary, alignEnd)
    }
}

@Composable
private fun DigitalMinimalClock(
    hour: Int,
    minute: Int,
    dateLine: String,
    scale: Float,
    inkColor: Color,
    subInkColor: Color,
    shadow: Shadow?,
    alignEnd: Boolean,
) {
    val timeText = remember(hour, minute) { "%02d:%02d".format(Locale.US, hour, minute) }
    Column(horizontalAlignment = if (alignEnd) Alignment.End else Alignment.CenterHorizontally) {
        NexoSingleLineText(
            text = timeText,
            style = TextStyle(
                color = inkColor,
                fontSize = (54f * scale).sp,
                fontWeight = FontWeight.ExtraLight,
                letterSpacing = (2.2f * scale).sp,
                fontFeatureSettings = "tnum",
                shadow = shadow,
            ),
        )
        Spacer(Modifier.height((4f * scale).dp))
        NexoSingleLineText(
            text = dateLine,
            style = TextStyle(color = subInkColor, fontSize = (13f * scale).sp, letterSpacing = (0.9f * scale).sp, shadow = shadow),
        )
    }
}

@Composable
private fun FlipCardClock(
    hour: Int,
    minute: Int,
    dateLine: String,
    scale: Float,
    darkTheme: Boolean,
    inkColor: Color,
    subInkColor: Color,
    alignEnd: Boolean,
) {
    val surface = if (darkTheme) Color.White.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.66f)
    val border = if (darkTheme) Color.White.copy(alpha = 0.22f) else Color.Black.copy(alpha = 0.09f)
    val split = if (darkTheme) Color.Black.copy(alpha = 0.30f) else Color.Black.copy(alpha = 0.10f)
    val tileW = (58f * scale).dp
    val tileH = (62f * scale).dp
    val corner = (12f * scale).dp
    Column(horizontalAlignment = if (alignEnd) Alignment.End else Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy((6f * scale).dp)) {
            FlipTile("%02d".format(Locale.US, hour), tileW, tileH, corner, 32f * scale, surface, border, split, inkColor)
            Column(verticalArrangement = Arrangement.spacedBy((7f * scale).dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val dot = (4.5f * scale).dp
                Box(Modifier.size(dot).clip(RoundedCornerShape(50)).background(inkColor.copy(alpha = 0.72f)))
                Box(Modifier.size(dot).clip(RoundedCornerShape(50)).background(inkColor.copy(alpha = 0.72f)))
            }
            FlipTile("%02d".format(Locale.US, minute), tileW, tileH, corner, 32f * scale, surface, border, split, inkColor)
        }
        Spacer(Modifier.height((6f * scale).dp))
        NexoSingleLineText(
            text = dateLine,
            style = TextStyle(color = subInkColor, fontSize = (12f * scale).sp, fontWeight = FontWeight.Medium, letterSpacing = (0.7f * scale).sp),
        )
    }
}

@Composable
private fun FlipTile(
    digits: String,
    width: Dp,
    height: Dp,
    corner: Dp,
    fontSizeSp: Float,
    surface: Color,
    border: Color,
    splitLine: Color,
    inkColor: Color,
) {
    val shape = remember(corner) { RoundedCornerShape(corner) }
    Box(
        modifier = Modifier.width(width).height(height).clip(shape).background(surface).border(0.75.dp, border, shape),
        contentAlignment = Alignment.Center,
    ) {
        NexoSingleLineText(
            text = digits,
            style = TextStyle(color = inkColor, fontSize = fontSizeSp.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
        )
        Box(Modifier.fillMaxWidth().height(0.8.dp).background(splitLine))
    }
}

@Composable
private fun AnalogMinimalClock(
    hour: Int,
    minute: Int,
    dateLine: String,
    scale: Float,
    darkTheme: Boolean,
    inkColor: Color,
    subInkColor: Color,
    accentColor: Color,
    alignEnd: Boolean,
) {
    val dialBg = if (darkTheme) Color.White.copy(alpha = 0.10f) else Color.White.copy(alpha = 0.52f)
    val dialRing = if (darkTheme) Color.White.copy(alpha = 0.24f) else Color.Black.copy(alpha = 0.12f)
    Column(horizontalAlignment = if (alignEnd) Alignment.End else Alignment.CenterHorizontally) {
        Canvas(modifier = Modifier.size((112f * scale).dp)) {
            val r = size.minDimension * 0.5f
            val c = Offset(size.width * 0.5f, size.height * 0.5f)
            drawCircle(color = dialBg, radius = r, center = c)
            drawCircle(color = dialRing, radius = r - 1.dp.toPx(), center = c, style = Stroke(1.dp.toPx()))
            for (i in 0 until 12) {
                val a = (i * 30.0 - 90.0) * (PI / 180.0)
                val q = i % 3 == 0
                drawCircle(
                    color = inkColor.copy(alpha = if (q) 0.85f else 0.38f),
                    radius = (if (q) 2.2f else 1.2f) * scale.coerceAtLeast(0.7f),
                    center = Offset(c.x + (cos(a) * r * 0.84f).toFloat(), c.y + (sin(a) * r * 0.84f).toFloat()),
                )
            }
            val ha = (((hour % 12) + minute / 60.0) * 30.0 - 90.0) * (PI / 180.0)
            val ma = (minute * 6.0 - 90.0) * (PI / 180.0)
            drawLine(
                color = inkColor,
                start = c,
                end = Offset(c.x + (cos(ha) * r * 0.48f).toFloat(), c.y + (sin(ha) * r * 0.48f).toFloat()),
                strokeWidth = (3.0f * scale).dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawLine(
                color = inkColor.copy(alpha = 0.88f),
                start = c,
                end = Offset(c.x + (cos(ma) * r * 0.70f).toFloat(), c.y + (sin(ma) * r * 0.70f).toFloat()),
                strokeWidth = (2.0f * scale).dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawCircle(color = accentColor, radius = (3.0f * scale).dp.toPx(), center = c)
        }
        Spacer(Modifier.height((6f * scale).dp))
        NexoSingleLineText(
            text = dateLine,
            style = TextStyle(color = subInkColor, fontSize = (12f * scale).sp, letterSpacing = (0.7f * scale).sp),
        )
    }
}
