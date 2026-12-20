package io.github.mangi.nexo.ui.screens.localmodel

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelRuntimeState
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.components.UnifiedBrandAvatar
import io.github.mangi.nexo.ui.components.localModelBrandLogoRes
import io.github.mangi.nexo.ui.components.nexoPressScale
import io.github.zhh_lgtm.nexo.ui.providers.LocalModelSlotCategory
import io.github.zhh_lgtm.nexo.ui.providers.LocalModelSlotState
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal enum class LocalModelNoticeTone { INFO, SUCCESS, ERROR }

internal fun formatLocalModelMeta(
    displayName: String,
    format: LocalModelFormat,
    sizeBytes: Long,
): String {
    val formatLabel = format.name.replace('_', '-')
    val sizeText = formatLocalModelBytes(sizeBytes)
    val lowerName = displayName.lowercase()
    val lowerFormat = formatLabel.lowercase()
    val alreadyHasFormat = lowerFormat in lowerName ||
        (format == LocalModelFormat.LITERT_LM && "litert" in lowerName)
    return if (alreadyHasFormat) sizeText else "$formatLabel · $sizeText"
}

@Composable
internal fun LocalModelSlotIcon(slot: LocalModelSlotState) {
    val current = slot.items.firstOrNull { it.running }
        ?: slot.items.firstOrNull { it.id == slot.selectedId }
        ?: slot.items.firstOrNull()
    val (fallbackIcon, tint) = when (slot.category) {
        LocalModelSlotCategory.TEXT -> NexoIcons.ChatBubbleOutline to Color(0xFF2E6BFF)
        LocalModelSlotCategory.VISION -> NexoIcons.Image to Color(0xFF8B5CF6)
        LocalModelSlotCategory.ASR -> NexoIcons.Mic to Color(0xFF10B981)
        LocalModelSlotCategory.TTS -> NexoIcons.GraphicEq to Color(0xFFF59E0B)
        LocalModelSlotCategory.EMBEDDING -> NexoIcons.Hub to Color(0xFF06B6D4)
    }
    UnifiedBrandAvatar(
        logoRes = current?.let { localModelBrandLogoRes(it.name) ?: localModelBrandLogoRes(it.id) },
        fallbackIcon = fallbackIcon,
        tint = tint,
        size = 36.dp,
        cornerRadius = 10.dp,
    )
}

@Composable
internal fun LocalRuntimeStatusBadge(
    state: LocalModelRuntimeState,
    running: Boolean,
    hasModel: Boolean,
    stopping: Boolean = false,
) {
    val color = when {
        running -> StatusSuccess
        state == LocalModelRuntimeState.FAILED -> MiuixTheme.colorScheme.error
        else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
    }
    val label = when {
        stopping -> stringResource(R.string.local_models_runtime_stopping)
        state == LocalModelRuntimeState.STARTING -> stringResource(R.string.local_models_runtime_state_starting)
        state == LocalModelRuntimeState.GENERATING -> stringResource(R.string.local_models_runtime_state_generating)
        state == LocalModelRuntimeState.FAILED -> stringResource(R.string.local_models_runtime_state_failed)
        running -> "运行中"
        hasModel -> "待命"
        else -> stringResource(R.string.local_models_runtime_state_not_installed)
    }
    Row(
        modifier = Modifier
            .squircleSurface(color.copy(alpha = 0.11f), 999.dp)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(Modifier.size(6.dp).background(color, CircleShape))
        Text(
            label,
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.5.sp, lineHeight = 15.sp),
            fontWeight = FontWeight.SemiBold,
            color = color,
            maxLines = 1,
        )
    }
}

@Composable
internal fun LocalCompactAction(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    prominent: Boolean = false,
    danger: Boolean = false,
    iconOnly: Boolean = false,
    height: Dp = 34.dp,
    fixedWidth: Dp? = null,
    iconSize: Dp = 15.dp,
) {
    val colors = MiuixTheme.colorScheme
    val isDark = LocalNexoThemeTokens.current.isDark
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val shape = RoundedCornerShape(height / 2)
    val accent = when {
        danger -> colors.error
        prominent -> colors.primary
        else -> colors.onSurface
    }
    val backgroundColor = when {
        danger -> colors.error.copy(alpha = if (isDark) 0.22f else 0.11f)
        prominent -> colors.primary.copy(alpha = if (isDark) 0.22f else 0.12f)
        else -> colors.onSurface.copy(alpha = if (isDark) 0.08f else 0.045f)
    }
    val borderColor = when {
        danger -> colors.error.copy(alpha = if (isDark) 0.42f else 0.28f)
        prominent -> colors.primary.copy(alpha = if (isDark) 0.42f else 0.28f)
        else -> colors.outline.copy(alpha = if (isDark) 0.30f else 0.22f)
    }
    val effectiveBg = if (pressed && enabled) {
        backgroundColor.copy(alpha = (backgroundColor.alpha + 0.08f).coerceAtMost(0.45f))
    } else {
        backgroundColor
    }
    val contentAlpha = if (enabled) 1f else 0.42f
    Row(
        modifier = Modifier
            .height(height)
            .then(
                when {
                    fixedWidth != null -> Modifier.width(fixedWidth)
                    iconOnly -> Modifier.width(height)
                    else -> Modifier
                },
            )
            .nexoPressScale(interactionSource, enabled = enabled, pressedScale = 0.95f, label = "local-act-$description")
            .clip(shape)
            .background(effectiveBg, shape)
            .border(0.75.dp, borderColor, shape)
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = if (iconOnly || fixedWidth != null) 0.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = accent.copy(alpha = contentAlpha),
            modifier = Modifier.size(iconSize),
        )
        if (!iconOnly) {
            Text(
                text = description,
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 16.sp),
                fontWeight = FontWeight.SemiBold,
                color = accent.copy(alpha = contentAlpha),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun LocalModelNotice(
    message: String,
    tone: LocalModelNoticeTone,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
) {
    val (icon, tint) = when (tone) {
        LocalModelNoticeTone.INFO -> NexoIcons.Security to MiuixTheme.colorScheme.primary
        LocalModelNoticeTone.SUCCESS -> NexoIcons.CheckCircle to StatusSuccess
        LocalModelNoticeTone.ERROR -> NexoIcons.WarningAmber to MiuixTheme.colorScheme.error
    }
    Card(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp))
                Text(
                    message,
                    style = MiuixTheme.textStyles.body2,
                    color = if (tone == LocalModelNoticeTone.ERROR) tint else MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                if (onDismiss != null) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = NexoIcons.Close,
                            contentDescription = stringResource(R.string.local_models_clear_download),
                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
            if (actionLabel != null && onAction != null) {
                TextButton(
                    text = actionLabel,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onAction,
                )
            }
        }
    }
}
