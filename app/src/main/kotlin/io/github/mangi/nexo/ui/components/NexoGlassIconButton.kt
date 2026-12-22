package io.github.mangi.nexo.ui.components

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.ui.unit.dp

/**
 * 全软件统一的光学立体图标按钮：
 * - [elevated] = true：悬浮晶透镜胶囊（在拥有实时采样源时自动激活折射毛玻璃，否则自动退化为高光立体胶囊）；
 * - [elevated] = false：内嵌轻盈图标钮（常态无框通透，按下/选中泛起液态圆晕）。
 */
@Suppress("UNUSED_PARAMETER")
@Composable
internal fun NexoGlassIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    size: Dp = 38.dp,
    cornerRadius: Dp = size / 2,
    selected: Boolean = false,
    elevated: Boolean = true,
    accent: Color = MiuixTheme.colorScheme.primary,
    shadowElevation: Dp = if (elevated) 1.5.dp else 0.dp,
    sampleLiveBackdrop: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    GlassIconSurface(
        onClick, modifier, enabled, size, cornerRadius, selected, elevated, accent,
        shadowElevation, interaction,
        feedback = Modifier.nexoPressScale(interaction, enabled, 0.90f, "glass-icon-btn"),
        content = content,
    )
}
