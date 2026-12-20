package io.github.mangi.nexo.ui.screens.memory

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.components.NexoGlassIconButton
import io.github.mangi.nexo.ui.components.NexoIconButton
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoWindowListPopup
import io.github.mangi.nexo.ui.components.nexoGlassDropdownColors
import io.github.mangi.nexo.ui.components.scaledNexoCorner
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun MemoryWorkspaceChromeCard(content: @Composable ColumnScope.() -> Unit) {
    val tokens = LocalNexoDesignTokens.current
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)
    if (tokens.skin.isGlass) {
        NexoSettingsCard(modifier, insideMargin = PaddingValues(0.dp), content = content)
    } else {
        val colors = MiuixTheme.colorScheme
        Card(
            modifier = modifier,
            cornerRadius = 12.dp.scaledNexoCorner(tokens.cornerRadiusScale),
            insideMargin = PaddingValues(vertical = 2.dp),
            colors = CardDefaults.defaultColors(colors.surfaceContainer, colors.onSurface),
            content = content,
        )
    }
}

@Composable
internal fun MemoryWorkspaceSettingsMenu(
    enabled: Boolean,
    onSettings: () -> Unit,
    onActivity: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val glass = LocalNexoDesignTokens.current.skin.isGlass
    val menuItems = listOf(
        DropdownItem(text = "记忆活动", onClick = onActivity),
        DropdownItem(text = "自动记忆与学习设置", onClick = onSettings),
    )
    Box(Modifier.padding(end = 6.dp)) {
        val gear: @Composable () -> Unit = {
            Icon(
                imageVector = NexoIcons.Settings,
                contentDescription = "记忆设置与管理",
                modifier = Modifier.size(20.dp),
                tint = if (enabled) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.disabledOnSurface,
            )
        }
        if (glass) {
            NexoGlassIconButton(onClick = { expanded = true }, enabled = enabled, selected = expanded, size = 44.dp) {
                gear()
            }
        } else {
            NexoIconButton(onClick = { expanded = true }, enabled = enabled, holdDownState = expanded,
                minWidth = 44.dp, minHeight = 44.dp, content = gear)
        }
        val dropdownColors = nexoGlassDropdownColors()
        NexoWindowListPopup(
            show = expanded,
            alignment = PopupPositionProvider.Align.End,
            enableWindowDim = false,
            onDismissRequest = { expanded = false },
        ) {
            ListPopupColumn {
                menuItems.forEachIndexed { index, item ->
                    DropdownImpl(
                        item = item,
                        optionSize = menuItems.size,
                        isSelected = false,
                        index = index,
                        dropdownColors = dropdownColors,
                        enabled = item.enabled,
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
