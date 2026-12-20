package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.zhh_lgtm.nexo.ui.foundation.resolveNexoButtonCornerRadius
import io.github.zhh_lgtm.nexo.ui.foundation.resolveNexoButtonMinHeight
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Scoped to statistics, file viewers and the browser; existing composer controls stay intact. */
@Composable
internal fun NexoCompactAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    selected: Boolean = false,
    horizontalPadding: Dp = 11.dp,
    role: Role = Role.Button,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoDesignTokens.current
    val appearance = LocalAppearanceSettings.current
    val effectiveRadius = resolveNexoButtonCornerRadius(
        baseCornerRadius = 13.dp,
        cornerRadiusScale = tokens.cornerRadiusScale,
        buttonCornerScale = appearance.buttonCornerScale,
    )
    val effectiveMinHeight = resolveNexoButtonMinHeight(
        baseMinHeight = 40.dp,
        buttonHeightScale = appearance.buttonHeightScale,
    )
    val interaction = remember { MutableInteractionSource() }
    val foreground = if (selected) {
        colors.primary
    } else colors.onSurface
    val surfaceModifier = Modifier.nexoControlSurface(
        cornerRadius = effectiveRadius,
        accent = colors.primary,
        elevated = false,
        selected = selected,
        pressed = false,
        shadowElevation = 0.dp,
        scaleCorner = false,
    )
    Row(
        modifier = modifier
            .widthIn(min = 44.dp)
            .heightIn(min = effectiveMinHeight)
            .nexoPressScale(interaction, enabled, 0.95f, "compact:$text")
            .alpha(if (enabled) 1f else 0.45f)
            .then(surfaceModifier)
            .semantics { this.selected = selected }
            .clickable(
                interactionSource = interaction,
                indication = nexoRippleIndication(),
                enabled = enabled,
                role = role,
                onClick = onClick,
            )
            .padding(horizontal = horizontalPadding, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) NexoSculptedIcon(icon = icon, contentDescription = null, size = 16.dp, tint = foreground)
        if (text.isNotEmpty()) NexoSingleLineText(
            text,
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 13.sp, lineHeight = 18.sp),
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            color = foreground,
        )
    }
}

@Composable
internal fun NexoSegmentedTabs(
    tabs: List<String>,
    selectedTabIndex: Int,
    onTabSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    NexoFluidSegmentedTabs(
        tabs = tabs,
        selectedTabIndex = selectedTabIndex,
        onTabSelected = onTabSelected,
        modifier = modifier,
    )
}
