package io.github.zhh_lgtm.nexo.ui.providers

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

enum class ProviderListStatusTone { Neutral, Positive, Error }

/** Provider details and selection are separate actions. The host supplies its themed surface and branding. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ProviderListRow(
    name: String,
    enabled: Boolean,
    selected: Boolean,
    status: String,
    statusTone: ProviderListStatusTone,
    positiveStatusColor: Color,
    modelCount: String,
    onOpen: () -> Unit,
    onDelete: (() -> Unit)?,
    onSelect: () -> Unit,
    surface: @Composable (Modifier, @Composable () -> Unit) -> Unit,
    icon: @Composable () -> Unit,
    selectedBadge: @Composable () -> Unit,
    balanceBadge: (@Composable () -> Unit)? = null,
) {
    val opacity = if (enabled) 1f else 0.56f
    val spacing = LocalNexoThemeTokens.current.spacing
    val verticalPad = spacing.rowVertical.coerceIn(11.dp, 16.dp)
    val statusColor = when (statusTone) {
        ProviderListStatusTone.Positive -> positiveStatusColor
        ProviderListStatusTone.Error -> MiuixTheme.colorScheme.error
        ProviderListStatusTone.Neutral -> MiuixTheme.colorScheme.onSurfaceVariantSummary
    }
    val dotColor = when (statusTone) {
        ProviderListStatusTone.Neutral -> statusColor.copy(alpha = 0.45f)
        else -> statusColor
    }
    surface(
        Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onOpen, onLongClick = onDelete)
            .graphicsLayer { alpha = opacity },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = verticalPad),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier.size(32.dp),
                contentAlignment = Alignment.Center,
            ) {
                icon()
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = name,
                        modifier = Modifier.weight(1f, fill = false),
                        style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, lineHeight = 20.sp),
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (selected) selectedBadge()
                    balanceBadge?.invoke()
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Text(
                        text = status,
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 12.sp, lineHeight = 16.sp),
                        color = statusColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "·",
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 12.sp, lineHeight = 16.sp),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Text(
                        text = modelCount,
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 12.sp, lineHeight = 16.sp),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            ProviderSelectionIndicator(
                selected = selected,
                enabled = enabled,
                onSelect = onSelect,
            )
        }
    }
}

@Composable
private fun ProviderSelectionIndicator(
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    val primary = MiuixTheme.colorScheme.primary
    val onPrimary = MiuixTheme.colorScheme.onPrimary
    val ringColor = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.28f)
    val interaction = remember { MutableInteractionSource() }
    val toggleModifier = if (enabled) {
        Modifier.triStateToggleable(
            state = ToggleableState(selected),
            interactionSource = interaction,
            indication = null,
            enabled = true,
            role = Role.Checkbox,
            onClick = onSelect,
        )
    } else {
        Modifier.semantics {
            toggleableState = ToggleableState(selected)
        }
    }
    Box(
        modifier = Modifier
            .size(36.dp)
            .then(toggleModifier),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(22.dp)) {
            val radius = size.minDimension / 2f
            if (selected) {
                drawCircle(color = primary, radius = radius)
                val check = Path().apply {
                    moveTo(size.width * 0.28f, size.height * 0.52f)
                    lineTo(size.width * 0.44f, size.height * 0.68f)
                    lineTo(size.width * 0.74f, size.height * 0.35f)
                }
                drawPath(
                    path = check,
                    color = onPrimary,
                    style = Stroke(
                        width = 2.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )
            } else {
                val strokeWidth = 1.5.dp.toPx()
                drawCircle(
                    color = ringColor,
                    radius = radius - strokeWidth / 2f,
                    style = Stroke(width = strokeWidth),
                )
            }
        }
    }
}
