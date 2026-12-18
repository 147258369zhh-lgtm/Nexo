package io.github.mangi.nexo.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import io.github.mangi.nexo.data.model.AppearanceGlassStyle
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoWindowListPopup as WindowListPopup
import androidx.compose.ui.unit.dp

/**
 * Resolves a compact responsive width for chat composer popups (~60%–65% of prior/screen width,
 * bounded to 176–208dp so controls stay refined without crowding or clipping).
 */
@Composable
internal fun rememberComposerPopupWidth(preferredWidth: Dp): Dp {
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val responsiveCap = if (screenWidthDp > 0) (screenWidthDp * 0.72f).dp else preferredWidth
    return minOf(preferredWidth, responsiveCap).coerceIn(176.dp, 268.dp)
}

/**
 * 隔离输入栏锚点纵坐标：未展开任何弹层时零订阅者（键盘起落 0 次重组）；
 * 弹层挂载后仅由当前弹层作用域订阅 [observeTopPx]，在键盘收起或输入栏伸缩时实时同步高度与位置。
 */
@Stable
internal class ComposerPopupAnchorState {
    var rawTopPx: Int = 0
        private set
    private val liveTopPx = mutableIntStateOf(0)

    fun update(topPx: Int) {
        rawTopPx = topPx
        if (liveTopPx.intValue != topPx) {
            liveTopPx.intValue = topPx
        }
    }

    fun observeTopPx(): Int = liveTopPx.intValue
}

/** One host and one continuous-curvature outline for attachment, nested choices and session controls. */
@Composable
internal fun ComposerPopup(
    show: Boolean,
    anchorTopPx: Int,
    maxHeight: Dp,
    onDismiss: () -> Unit,
    width: Dp = ChatInputPopupWidth,
    alignment: PopupPositionProvider.Align = PopupPositionProvider.Align.TopStart,
    opaqueSurface: Boolean = false,
    anchorTopPxProvider: (() -> Int)? = null,
    maxHeightProvider: (() -> Dp)? = null,
    anchorLeftPx: Int? = null,
    content: @Composable () -> Unit,
) {
    var mounted by remember { mutableStateOf(show) }
    if (show && !mounted) mounted = true
    if (!show && !mounted) return
    val resolvedAnchorTopPx = anchorTopPxProvider?.invoke() ?: anchorTopPx
    val resolvedMaxHeight = maxHeightProvider?.invoke() ?: maxHeight
    val effectiveShow = show && resolvedAnchorTopPx > 0
    var wasShown by remember { mutableStateOf(effectiveShow) }
    if (effectiveShow && !wasShown) wasShown = true
    LaunchedEffect(show, wasShown) {
        if (!show && !wasShown) mounted = false
    }
    val currentShow by rememberUpdatedState(show)
    val resolvedWidth = rememberComposerPopupWidth(width)
    val base = MiuixTheme.colorScheme
    val tokens = LocalNexoDesignTokens.current
    val glass = tokens.skin.isGlass
    val light = base.background.luminance() > 0.5f
    val opaqueFill = if (opaqueSurface) nexoOverlayColorScheme().surfaceContainer.copy(alpha = 1f) else null
    val containerFill = if (glass) {
        Color.Transparent
    } else if (light) {
        Color(0xFFF6F6F8)
    } else {
        Color(0xFF23252B)
    }
    val colors = remember(base, containerFill) { base.copy(surfaceContainer = containerFill) }
    val provider = remember(resolvedAnchorTopPx, anchorLeftPx) {
        InputPopupPositionProvider(inputContainerTopPxProvider = { resolvedAnchorTopPx }, anchorLeftPx = anchorLeftPx)
    }
    MiuixTheme(colors = colors, textStyles = MiuixTheme.textStyles) {
        WindowListPopup(
            show = effectiveShow,
            popupPositionProvider = provider,
            alignment = alignment,
            enableWindowDim = false,
            onDismissRequest = onDismiss,
            onDismissFinished = {
                wasShown = false
                if (!currentShow) mounted = false
            },
            maxHeight = resolvedMaxHeight,
            minWidth = resolvedWidth,
            cornerRadius = 15.dp,
            opaqueSurface = opaqueSurface,
        ) {
            if (opaqueFill != null) {
                val shape = remember { smoothShape(15.dp) }
                Box(Modifier.width(resolvedWidth).clip(shape).background(opaqueFill)) { content() }
            } else if (glass) {
                // NexoWindowListPopup already renders ONE clean NexoGlassPopupSurface container.
                Box(modifier = Modifier.width(resolvedWidth)) {
                    content()
                }
            } else {
                val shape = remember { smoothShape(15.dp) }
                Box(
                    Modifier
                        .width(resolvedWidth)
                        .clip(shape)
                        .background(containerFill, shape)
                        .border(
                            0.5.dp,
                            if (light) Color(0xFFD0D3DA).copy(alpha = 0.65f) else Color.White.copy(alpha = 0.11f),
                            shape,
                        ),
                ) {
                    content()
                }
            }
        }
    }
}

@Composable
internal fun composerPopupItemColor(): Color {
    val tokens = LocalNexoDesignTokens.current
    val glass = tokens.skin.isGlass
    val clear = glass && tokens.glassStyle == AppearanceGlassStyle.CLEAR
    val light = MiuixTheme.colorScheme.background.luminance() > 0.5f
    return when {
        !glass -> if (light) Color.White else Color(0xFF32343B)
        light -> Color.White.copy(alpha = if (clear) 0.34f else 0.48f)
        else -> Color(0xFF202227).copy(alpha = if (clear) 0.34f else 0.50f)
    }
}
