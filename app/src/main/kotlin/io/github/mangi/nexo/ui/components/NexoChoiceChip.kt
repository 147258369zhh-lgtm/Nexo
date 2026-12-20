package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Apple-grade selectable capsule chip: crisp 0.5dp hairline when unselected,
 * clean accent tint + refined hairline when selected (no heavy shadows or double rims).
 */
@Composable
internal fun NexoChoiceChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val themeTokens = LocalNexoThemeTokens.current
    val colors = MiuixTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val container by animateColorAsState(
        targetValue = if (selected) {
            colors.primary.copy(alpha = if (themeTokens.isDark) 0.22f else 0.12f)
        } else {
            themeTokens.surface.nestedWell.copy(alpha = if (themeTokens.isDark) 0.52f else 0.72f)
        },
        animationSpec = tween(durationMillis = NexoMotion.state),
        label = "choice_chip_container",
    )
    val content by animateColorAsState(
        targetValue = when {
            !enabled -> colors.disabledOnSecondaryVariant
            selected -> colors.primary
            else -> colors.onSurface
        },
        animationSpec = tween(durationMillis = NexoMotion.state),
        label = "choice_chip_content",
    )
    val border by animateColorAsState(
        targetValue = if (selected) {
            colors.primary.copy(alpha = if (themeTokens.isDark) 0.40f else 0.26f)
        } else {
            themeTokens.border.hairlineColor
        },
        animationSpec = tween(durationMillis = NexoMotion.state),
        label = "choice_chip_border",
    )
    val pressed by interactionSource.collectIsPressedAsState()
    val chipRadius = themeTokens.radius.md
    NexoSingleLineText(
        text = text,
        style = MiuixTheme.textStyles.footnote1.copy(
            fontSize = 13.sp,
            lineHeight = 18.sp,
            letterSpacing = themeTokens.typography.labelLetterSpacing,
        ),
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        color = content,
        modifier = modifier
            .nexoPressScale(
                interactionSource = interactionSource,
                enabled = enabled,
                pressedScale = 0.96f,
                label = "choice_chip_press",
            )
            .semantics { this.selected = selected }
            .then(
                if (themeTokens.isGlass) {
                    Modifier.nexoControlSurface(
                        cornerRadius = chipRadius,
                        accent = colors.primary,
                        elevated = false,
                        selected = selected,
                        pressed = pressed && enabled,
                        shadowElevation = 0.dp,
                        scaleCorner = false,
                    )
                } else {
                    Modifier
                        .squircleSurface(color = container, cornerRadius = chipRadius)
                        .squircleBorder(
                            width = themeTokens.border.hairlineWidth,
                            color = border,
                            cornerRadius = chipRadius,
                        )
                },
            )
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = nexoRippleIndication(),
                onClick = onClick,
            )
            .padding(
                horizontal = themeTokens.spacing.chipHorizontal + 1.dp,
                vertical = themeTokens.spacing.chipVertical + 1.dp,
            ),
    )
}
