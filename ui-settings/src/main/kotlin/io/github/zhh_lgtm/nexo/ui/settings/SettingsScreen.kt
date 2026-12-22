package io.github.zhh_lgtm.nexo.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Host adapters bind existing app-wide primitives without exposing navigation or storage here. */
interface SettingsSlots {
    @Composable fun BackHandler(enabled: Boolean, onBack: () -> Unit)

    @Composable fun Page(
        state: LazyListState,
        onBack: () -> Unit,
        search: @Composable () -> Unit,
        background: @Composable (Dp) -> Unit,
        content: LazyListScope.() -> Unit,
    )

    @Composable fun Input(
        query: String,
        onQueryChange: (String) -> Unit,
        onSearch: () -> Unit,
        modifier: Modifier,
        label: String,
        leadingIcon: @Composable () -> Unit,
        trailingIcon: (@Composable () -> Unit)?,
    )

    @Composable fun Header(title: String)
    @Composable fun Surface()
    @Composable fun DividerInset(hasIcon: Boolean): Dp?
    @Composable fun Tile(icon: ImageVector, tint: SettingsTint)
    @Composable fun Badge(text: String, warning: Boolean, modifier: Modifier)

    @Composable fun Arrow(
        title: String,
        summary: String?,
        startAction: (@Composable () -> Unit)?,
        endActions: (@Composable RowScope.() -> Unit)?,
        onClick: () -> Unit,
    )
}

@Composable
fun SettingsScreen(
    slots: SettingsSlots,
    searchLabel: String,
    emptyLabel: String,
    search: (String) -> List<SettingsSearchHit>,
    summary: @Composable (SettingsDestination) -> SettingsSummary,
    onNavigate: (SettingsDestination) -> Unit,
    onInbox: () -> Unit,
    onBack: () -> Unit,
) {
    val homeList = rememberLazyListState()
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    var query by rememberSaveable { mutableStateOf("") }
    val searching = query.isNotBlank()
    val dismissKeyboard = {
        focusManager.clearFocus()
        keyboardController?.hide()
        Unit
    }
    slots.BackHandler(enabled = searching) {
        query = ""
        dismissKeyboard()
    }
    LaunchedEffect(query) {
        if (searching) homeList.scrollToItem(0)
    }
    val groups = remember(query, search) {
        settingsGroups(searching, if (searching) search(query) else emptyList())
    }
    slots.Page(
        state = homeList,
        onBack = onBack,
        search = { SettingsSearchField(slots, searchLabel, query, { query = it }, dismissKeyboard) },
        background = { sidePadding -> SettingsGroupBackgrounds(homeList, groups, sidePadding, slots) },
    ) {
        if (groups.isEmpty()) {
            item(key = "settings_search_empty", contentType = "settings_search_empty") {
                Text(
                    emptyLabel,
                    modifier = Modifier.padding(24.dp),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
        groups.forEach { group ->
            item(key = group.key, contentType = "settings_header") { slots.Header(group.title) }
            items(
                count = group.rows.size,
                key = { group.rows[it].key },
                contentType = { if (searching) "settings_hit" else "settings_preference" },
            ) { index ->
                val entry = group.rows[index]
                SettingsGroupRow(index, group.rows.lastIndex, entry is SettingsDestination, slots) {
                    when (entry) {
                        is SettingsDestination -> SettingsPreference(
                            entry, slots, summary(entry), onNavigate, onInbox,
                        )
                        is SettingsSearchHit -> slots.Arrow(entry.title, entry.group, null, null) {
                            dismissKeyboard()
                            entry.open()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsPreference(
    entry: SettingsDestination,
    slots: SettingsSlots,
    summary: SettingsSummary,
    onNavigate: (SettingsDestination) -> Unit,
    onInbox: () -> Unit,
) {
    val pending = summary.pendingCount
    slots.Arrow(
        title = entry.title,
        summary = summary.text,
        startAction = { slots.Tile(entry.icon(), entry.tint) },
        endActions = if (pending == null) null else {
            {
                slots.Badge(
                    text = if (pending > 0) "待批 $pending" else "收件箱",
                    warning = pending > 0,
                    modifier = Modifier.clickable(onClick = onInbox),
                )
            }
        },
        onClick = { onNavigate(entry) },
    )
}

@Composable
private fun SettingsSearchField(
    slots: SettingsSlots,
    label: String,
    query: String,
    onChange: (String) -> Unit,
    dismissKeyboard: () -> Unit,
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    Box(
        Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        slots.Input(
            query = query,
            onQueryChange = onChange,
            onSearch = dismissKeyboard,
            label = label,
            leadingIcon = {
                Icon(
                    imageVector = NexoIcons.Search,
                    contentDescription = label,
                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(start = 12.dp, end = 6.dp).size(18.dp),
                )
            },
            trailingIcon = if (query.isNotEmpty()) {
                {
                    Icon(
                        imageVector = NexoIcons.Close,
                        contentDescription = "清除搜索",
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier
                            .clickable { onChange("") }
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                            .size(18.dp),
                    )
                }
            } else null,
            modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(),
        )
    }
}
