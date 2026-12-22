package io.github.mangi.nexo.ui.screens.capability

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.NexoGlassIconButton
import io.github.mangi.nexo.ui.components.NexoIconButton
import io.github.mangi.nexo.ui.components.NexoInteractiveRow
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.components.NexoTypography
import io.github.mangi.nexo.ui.components.NexoWindowListPopup
import io.github.mangi.nexo.ui.components.PreferenceIcon
import io.github.mangi.nexo.ui.components.nexoGlassDropdownColors
import io.github.mangi.nexo.ui.components.nexoRippleIndication
import io.github.mangi.nexo.ui.components.rememberNexoInteractionSource
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import io.github.zhh_lgtm.nexo.ui.foundation.NexoPageLoadingIndicator
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun CapabilityCenterTabs(tabs: List<String>, selectedTab: Int, onTabSelected: (Int) -> Unit) {
    NexoSettingsTabs(tabs, selectedTab, onTabSelected)
}

@Composable
internal fun CapabilityGroup(content: @Composable () -> Unit) {
    val spacing = LocalNexoThemeTokens.current.spacing
    NexoSettingsCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = spacing.pageHorizontal)
            .padding(bottom = spacing.groupGap),
        insideMargin = PaddingValues(0.dp),
    ) {
        content()
    }
}

@Composable
internal fun CapabilityDivider() {
    val border = LocalNexoThemeTokens.current.border
    NexoHairlineDivider(
        startInset = 58.dp,
        endInset = 16.dp,
        color = border.dividerColor,
        thickness = border.dividerThickness,
    )
}

@Composable
internal fun CapabilityCenterOverflowButton(
    actions: List<Pair<String, () -> Unit>>,
    label: String = "能力中心菜单",
    enabled: Boolean = true,
) {
    if (actions.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    val items = remember(actions) {
        actions.map { (title, onClick) -> DropdownItem(text = title, onClick = onClick) }
    }
    Box(Modifier.padding(end = 4.dp)) {
        val iconContent: @Composable () -> Unit = {
            Icon(NexoIcons.MoreHoriz, contentDescription = label, modifier = Modifier.size(22.dp))
        }
        if (LocalNexoDesignTokens.current.skin.isGlass) {
            NexoGlassIconButton(onClick = { expanded = true }, enabled = enabled, selected = expanded, size = 44.dp) {
                iconContent()
            }
        } else {
            NexoIconButton(
                onClick = { expanded = true },
                enabled = enabled,
                holdDownState = expanded,
                minWidth = 44.dp,
                minHeight = 44.dp,
                content = iconContent,
            )
        }
        val colors = nexoGlassDropdownColors()
        NexoWindowListPopup(
            show = expanded,
            alignment = PopupPositionProvider.Align.End,
            enableWindowDim = false,
            onDismissRequest = { expanded = false },
        ) {
            ListPopupColumn {
                items.forEachIndexed { index, item ->
                    DropdownImpl(
                        item = item,
                        optionSize = items.size,
                        isSelected = false,
                        index = index,
                        dropdownColors = colors,
                        enabled = item.enabled && enabled,
                        onSelectedIndexChange = {
                            expanded = false
                            item.onClick?.invoke()
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun CapabilityDisclosure(title: String, summary: String, expanded: Boolean, onClick: () -> Unit) {
    val interaction = rememberNexoInteractionSource()
    val colors = MiuixTheme.colorScheme
    NexoInteractiveRow(
        interactionSource = interaction,
        enabled = true,
        modifier = Modifier.fillMaxWidth()
            .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
            .clickable(
                interactionSource = interaction,
                indication = nexoRippleIndication(),
                role = Role.Button,
                onClickLabel = if (expanded) "收起" else "展开",
                onClick = onClick,
            )
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body2.copy(
                    fontSize = NexoTypography.rowTitleSize, lineHeight = NexoTypography.rowTitleLineHeight,
                ),
                fontWeight = FontWeight.Medium,
            )
            Text(summary, style = MiuixTheme.textStyles.footnote1, color = colors.onSurfaceVariantSummary)
        }
        Icon(
            if (expanded) NexoIcons.ExpandLess else NexoIcons.ExpandMore,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = colors.onSurfaceVariantSummary,
        )
    }
}

@Composable
internal fun CapabilityEmptyRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 22.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PreferenceIcon(icon)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MiuixTheme.textStyles.body2)
            Text(
                subtitle,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

@Composable
internal fun CapabilityInlineWarning(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 19.sp),
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
    )
}

@Composable
internal fun CapabilityNote(text: String) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    NexoSettingsCard(Modifier.padding(horizontal = pageHorizontal, vertical = 3.dp)) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 20.sp),
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(16.dp),
        )
    }
}

@Composable
internal fun LoadingCapabilityRow() {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NexoPageLoadingIndicator(size = 22.dp)
        Spacer(Modifier.width(10.dp))
        Text(stringResource(R.string.capability_local_data_loading), style = MiuixTheme.textStyles.body2)
    }
}

@Composable
internal fun LocalCapabilityDataStatus(localLoading: Boolean, onRetry: () -> Unit) {
    if (localLoading) {
        LoadingCapabilityRow()
    } else {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("部分能力信息无法读取", color = MiuixTheme.colorScheme.error)
            NexoTextButton(text = stringResource(R.string.action_retry), onClick = onRetry)
        }
    }
}
