package io.github.zhh_lgtm.nexo.ui.foundation

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun frostedSurfaceMaskAlpha(hasBackdrop: Boolean, opacityMultiplier: Float = 1f): Float {
    val base = if (hasBackdrop) 0.68f else 0.88f
    return (base * opacityMultiplier.coerceIn(0.25f, 1.45f)).coerceAtMost(0.96f)
}

@Composable
fun NexoFrostedSurface(
    cornerRadius: Dp,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val tokens = LocalNexoThemeTokens.current
    val backdrop = LocalNexoBackdrop.current
    val shape = RoundedCornerShape(cornerRadius)
    Box(modifier.clip(shape).border(tokens.border.hairlineWidth, tokens.border.hairlineColor, shape)) {
        if (tokens.isGlass && backdrop != null) {
            NexoGlassBackdrop(Modifier.matchParentSize(), backdrop = backdrop, cornerRadius = cornerRadius, refract = false, scaleCorner = false)
        }
        Box(
            Modifier.matchParentSize().background(
                if (tokens.isGlass) MiuixTheme.colorScheme.surface.copy(alpha = frostedSurfaceMaskAlpha(backdrop != null))
                else tokens.surface.cardElevated,
                shape,
            ),
        )
        content()
    }
}
