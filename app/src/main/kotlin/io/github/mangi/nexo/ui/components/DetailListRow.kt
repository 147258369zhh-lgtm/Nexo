package io.github.mangi.nexo.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun DetailListRow(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    preview: String? = null,
    value: String? = null,
    enabled: Boolean = true,
    tone: NexoIconTone = NexoIconTone.MODEL,
    leading: (@Composable () -> Unit)? = null,
    showChevron: Boolean? = null,
    onClick: (() -> Unit)? = null,
) {
    val effectiveShowChevron = showChevron ?: (onClick != null)
    val interactionSource = rememberNexoInteractionSource()
    val glass = LocalNexoDesignTokens.current.skin.isGlass
    val hasPreview = !preview.isNullOrBlank()
    val hasSubtitle = !subtitle.isNullOrBlank()
    val singleLine = !hasPreview && !hasSubtitle
    val minHeight = when {
        singleLine && glass -> 52.dp
        singleLine -> 48.dp
        glass -> 64.dp
        else -> 60.dp
    }
    val appearance = LocalAppearanceSettings.current
    val baseVPad = appearance.rowVerticalPaddingDp.coerceIn(8f, 20f)
    val verticalPadding = when {
        singleLine -> (baseVPad * 0.82f).dp
        else -> (baseVPad * 0.96f).dp
    }

    NexoInteractiveRow(
        interactionSource = interactionSource,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        enabled = enabled,
                        interactionSource = interactionSource,
                        indication = nexoRippleIndication(),
                        onClick = onClick,
                    )
                } else {
                    Modifier
                },
            )
            .alpha(if (enabled) 1f else 0.48f)
            .padding(horizontal = NexoUiMetrics.cardPadding, vertical = verticalPadding),
    ) {
        when {
            leading != null -> leading()
            icon != null -> PreferenceIcon(icon, tone)
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(if (singleLine) 0.dp else 3.dp),
        ) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body2.copy(
                    fontSize = if (glass) 15.5.sp else NexoTypography.rowTitleSize,
                    lineHeight = NexoTypography.rowTitleLineHeight,
                ),
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (hasPreview) {
                Text(
                    text = preview!!,
                    style = MiuixTheme.textStyles.body2.copy(
                        fontSize = NexoTypography.valueSize,
                        lineHeight = NexoTypography.valueLineHeight,
                    ),
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.80f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (hasSubtitle) {
                Text(
                    text = subtitle!!,
                    style = MiuixTheme.textStyles.footnote2.copy(
                        fontSize = NexoTypography.supportingSize,
                        lineHeight = NexoTypography.supportingLineHeight,
                    ),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!value.isNullOrBlank() || effectiveShowChevron) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (!value.isNullOrBlank()) {
                    Text(
                        text = value,
                        modifier = Modifier.widthIn(max = 148.dp),
                        style = MiuixTheme.textStyles.footnote1.copy(
                            fontSize = if (glass) 13.5.sp else 13.sp,
                            lineHeight = 18.sp,
                            fontWeight = FontWeight.Normal,
                        ),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (effectiveShowChevron) {
                    Icon(
                        imageVector = NexoIcons.MirroredKeyboardArrowRight,
                        contentDescription = null,
                        modifier = Modifier.size(if (glass) 18.dp else 16.dp),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                    )
                }
            }
        }
    }
}
