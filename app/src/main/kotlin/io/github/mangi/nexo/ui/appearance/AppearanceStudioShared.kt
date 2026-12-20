package io.github.mangi.nexo.ui.appearance

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.AppearanceAccentColor
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal enum class AppearanceStudioTab(val label: String) {
    BASICS("基础与语言"),
    WALLPAPER_PET("壁纸与宠物"),
    ADVANCED_DIY("高自由度 DIY"),
}

internal class AppearanceStudioCallbacks(
    val previewLive: (hint: String, transform: (AppearanceSettings) -> AppearanceSettings) -> Unit,
    val update: (hint: String, transform: (AppearanceSettings) -> AppearanceSettings) -> Unit,
    val onOpenScaleDialog: (currentPercent: Float) -> Unit,
    val onOpenHexDialog: (initialHex: String) -> Unit,
    val onOpenMessageTypography: () -> Unit,
)

@Composable
internal fun DiyCollapsibleSection(
    title: String,
    badge: String,
    icon: ImageVector,
    tone: NexoIconTone,
    expanded: Boolean,
    onToggle: () -> Unit,
    headerAction: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val appearance = LocalAppearanceSettings.current
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val colors = MiuixTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val bMargin = (10f * appearance.cardSpacingScale.coerceIn(0.6f, 1.6f)).dp

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = pageHorizontal)
            .padding(bottom = bMargin),
        insideMargin = PaddingValues(0.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(horizontal = 16.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NexoIconTile(icon = icon, tone = tone)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MiuixTheme.textStyles.main.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = badge,
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            headerAction?.invoke()
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(colors.onSurface.copy(alpha = if (dark) 0.08f else 0.05f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (expanded) NexoIcons.ExpandLess else NexoIcons.ExpandMore,
                    contentDescription = if (expanded) "收起 $title" else "展开 $title",
                    modifier = Modifier.size(17.dp),
                    tint = colors.onSurfaceVariantActions,
                )
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .height(0.5.dp)
                        .background(colors.dividerLine.copy(alpha = 0.45f)),
                )
                content()
            }
        }
    }
}

internal fun accentSwatchColor(accent: AppearanceAccentColor, systemPrimary: Color): Color = when (accent) {
    AppearanceAccentColor.SYSTEM -> systemPrimary
    AppearanceAccentColor.BLUE -> Color(0xFF4285F4)
    AppearanceAccentColor.PURPLE -> Color(0xFF7C4DFF)
    AppearanceAccentColor.PINK -> Color(0xFFE91E63)
    AppearanceAccentColor.RED -> Color(0xFFEA4335)
    AppearanceAccentColor.ORANGE -> Color(0xFFFF5722)
    AppearanceAccentColor.YELLOW -> Color(0xFFFBBC04)
    AppearanceAccentColor.GREEN -> Color(0xFF34A853)
    AppearanceAccentColor.TEAL -> Color(0xFF00BCD4)
}

internal fun colorToHexRgb(color: Color): String {
    val rgb = color.toArgb() and 0xFFFFFF
    return String.format(Locale.US, "#%06X", rgb)
}

internal fun parseHexColor(raw: String): Color? {
    val cleaned = raw.trim().removePrefix("#")
    if (cleaned.length != 6) return null
    val parsed = cleaned.toLongOrNull(16) ?: return null
    return Color((0xFF000000L or parsed).toInt())
}

internal data class HslColor(val hue: Float, val saturation: Float, val lightness: Float)

internal fun colorToHsl(color: Color): HslColor {
    val r = color.red
    val g = color.green
    val b = color.blue
    val maxC = max(r, max(g, b))
    val minC = min(r, min(g, b))
    val delta = maxC - minC
    val l = (maxC + minC) * 0.5f
    val s = if (delta < 0.0001f) 0f else delta / (1f - abs(2f * l - 1f))
    val h = when {
        delta < 0.0001f -> 0f
        maxC == r -> 60f * (((g - b) / delta) % 6f)
        maxC == g -> 60f * (((b - r) / delta) + 2f)
        else -> 60f * (((r - g) / delta) + 4f)
    }
    return HslColor(
        hue = ((h % 360f) + 360f) % 360f,
        saturation = s.coerceIn(0.15f, 1f),
        lightness = l.coerceIn(0.25f, 0.80f),
    )
}

@Composable
internal fun HexAccentColorDialog(
    show: Boolean,
    initialHex: String,
    onDismiss: () -> Unit,
    onConfirm: (Color, String) -> Unit,
) {
    var hexInput by remember(show, initialHex) { mutableStateOf(initialHex.removePrefix("#")) }
    val parsedColor = remember(hexInput) { parseHexColor(hexInput) }
    val normalizedHex = remember(parsedColor) { parsedColor?.let(::colorToHexRgb) }
    val quickHexSwatches = remember {
        listOf("#2563EB", "#7C3AED", "#EC4899", "#E11D48", "#EA580C", "#059669", "#0D9488", "#0EA5E9")
    }

    WindowDialog(
        show = show,
        title = "自定义强调色 (HEX)",
        summary = "输入 6 位十六进制色值（如 3B82F6）实时定制全局主强调色",
        onDismissRequest = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(parsedColor ?: MiuixTheme.colorScheme.surfaceContainerHigh)
                        .border(1.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.35f), RoundedCornerShape(12.dp)),
                )
                TextField(
                    value = hexInput,
                    onValueChange = { raw ->
                        hexInput = raw.uppercase(Locale.US).filter { it in '0'..'9' || it in 'A'..'F' }.take(6)
                    },
                    label = "#RRGGBB",
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                quickHexSwatches.forEach { swatchHex ->
                    val swatchColor = parseHexColor(swatchHex) ?: Color.Blue
                    val selected = normalizedHex.equals(swatchHex, ignoreCase = true)
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(swatchColor)
                            .border(
                                width = if (selected) 2.dp else 1.dp,
                                color = if (selected) MiuixTheme.colorScheme.onSurface else Color.White.copy(alpha = 0.65f),
                                shape = CircleShape,
                            )
                            .clickable { hexInput = swatchHex.removePrefix("#") },
                    )
                }
            }
            if (normalizedHex != null) {
                Text(
                    text = "预览色值：$normalizedHex",
                    style = MiuixTheme.textStyles.footnote1.copy(fontFamily = FontFamily.Monospace),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            MiuixDialogActions(
                confirmText = stringResource(R.string.action_confirm),
                confirmEnabled = parsedColor != null,
                onCancel = onDismiss,
                onConfirm = {
                    val color = parsedColor ?: return@MiuixDialogActions
                    onConfirm(color, colorToHexRgb(color))
                },
            )
        }
    }
}
