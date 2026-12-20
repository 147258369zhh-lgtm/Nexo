package io.github.mangi.nexo.ui.pages.providers

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import io.github.mangi.nexo.application.model.UnavailableModelRef
import io.github.mangi.nexo.application.model.unavailableProvidersSummary
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoSculptedIcon
import io.github.mangi.nexo.ui.components.nexoPressScale
import io.github.zhh_lgtm.nexo.ui.foundation.resolveNexoButtonCornerRadius
import io.github.zhh_lgtm.nexo.ui.foundation.resolveNexoButtonMinHeight
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoOverlayDialog as OverlayDialog

@Composable
internal fun DestructiveCompactAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    horizontalPadding: Dp = 11.dp,
) {
    val themeTokens = LocalNexoThemeTokens.current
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
    val errorColor = MiuixTheme.colorScheme.error
    val container = errorColor.copy(alpha = if (themeTokens.isDark) 0.16f else 0.10f)
    val border = errorColor.copy(alpha = if (themeTokens.isDark) 0.30f else 0.20f)
    val shape = RoundedCornerShape(effectiveRadius)
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .widthIn(min = 44.dp)
            .heightIn(min = effectiveMinHeight)
            .nexoPressScale(interaction, enabled, 0.95f, "destructive:$text")
            .alpha(if (enabled) 1f else 0.45f)
            .clip(shape)
            .background(container, shape)
            .border(themeTokens.border.hairlineWidth, border, shape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = horizontalPadding, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            NexoSculptedIcon(icon = icon, contentDescription = null, size = 16.dp, tint = errorColor)
        }
        NexoSingleLineText(
            text = text,
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 13.sp, lineHeight = 18.sp),
            fontWeight = FontWeight.Medium,
            color = errorColor,
        )
    }
}

@Composable
internal fun UnavailableModelsBanner(
    count: Int,
    busy: Boolean,
    onDeleteClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (count <= 0) return
    val themeTokens = LocalNexoThemeTokens.current
    val errorColor = MiuixTheme.colorScheme.error
    val shape = RoundedCornerShape(themeTokens.radius.card)
    val bg = errorColor.copy(alpha = if (themeTokens.isDark) 0.14f else 0.08f)
    val stroke = errorColor.copy(alpha = if (themeTokens.isDark) 0.28f else 0.18f)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg, shape)
            .border(themeTokens.border.hairlineWidth, stroke, shape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(errorColor),
        )
        NexoSingleLineText(
            text = "检测到 $count 个不可用模型",
            modifier = Modifier.weight(1f),
            style = MiuixTheme.textStyles.body2,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onSurface,
        )
        DestructiveCompactAction(
            text = if (busy) "处理中…" else "本地处理",
            enabled = !busy,
            onClick = onDeleteClick,
            horizontalPadding = 12.dp,
        )
    }
}

@Composable
internal fun UnavailableModelsConfirmDialog(
    refs: List<UnavailableModelRef>,
    deleting: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (delete: Boolean) -> Unit,
) {
    if (refs.isEmpty()) return
    val summary = buildString {
        append("共 ${refs.size} 个探测失败的模型")
        val providers = unavailableProvidersSummary(refs)
        if (providers.isNotBlank()) {
            append("（$providers）")
        }
        append("。隐藏仅停用，可重新启用。强制删除会移除本地配置及相关绑定，无法撤销。")
    }
    OverlayDialog(
        show = true,
        title = "处理不可用模型",
        summary = summary,
        onDismissRequest = { if (!deleting) onDismiss() },
    ) {
        NexoEqualButtonRow(
            actions = listOf(
                NexoDialogActionSpec("本地隐藏", { onConfirm(false) }, enabled = !deleting, primary = true),
                NexoDialogActionSpec("取消", onDismiss, enabled = !deleting),
                NexoDialogActionSpec("强制删除", { onConfirm(true) }, enabled = !deleting, destructive = true),
            ),
        )
    }
}
