package io.github.mangi.nexo.ui.screens.browser

import io.github.mangi.nexo.agent.browser.BrowserSearchEngine
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bookmarks
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.FindInPage
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.LibraryAdd
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.browser.AgentBrowserSession
import io.github.mangi.nexo.agent.browser.BrowserSessionSnapshot
import io.github.mangi.nexo.agent.browser.BrowserTabSummary
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoWindowListPopup as WindowListPopup
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import io.github.mangi.nexo.ui.components.smoothShape
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun BrowserAddressBar(
    snapshot: BrowserSessionSnapshot,
    address: TextFieldValue,
    onAddressChange: (TextFieldValue) -> Unit,
    focused: Boolean,
    onFocusChange: (Boolean) -> Unit,
    actionPending: Boolean,
    showStartPageChrome: Boolean = false,
    onExit: () -> Unit,
    onGo: () -> Unit,
    onBack: () -> Unit,
    onForward: () -> Unit,
    onRefreshOrStop: () -> Unit,
    onOpenExternal: () -> Unit,
    onClosePage: () -> Unit,
    onClearData: () -> Unit,
    onScanQr: () -> Unit,
    onFinishTakeover: () -> Unit,
    desktopMode: Boolean = false,
    onToggleDesktopMode: () -> Unit = {},
    onNewTab: () -> Unit = {},
    searchEngineLabel: String = BrowserSearchEngine.defaultForLocale().label,
    onChooseSearchEngine: () -> Unit = {},
    onShowPageInfo: () -> Unit = {},
    addressFocusRequester: FocusRequester = remember { FocusRequester() },
    adBlockEnabled: Boolean = true,
    onToggleAdBlock: () -> Unit = {},
    darkWebEnabled: Boolean = false,
    onToggleDarkWeb: () -> Unit = {},
    onOpenBookmarksHistory: () -> Unit = {},
    onStartFindInPage: () -> Unit = {},
    onOpenReaderMode: () -> Unit = {},
    onClipToKnowledgeBase: () -> Unit = {},
    onGoHome: () -> Unit = {},
) {
    val colors = MiuixTheme.colorScheme
    val addressLabel = stringResource(R.string.browser_search_or_address)
    val isHttpPage = snapshot.url.startsWith("http://") || snapshot.url.startsWith("https://")

    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showStartPageChrome) {
            BrowserControlButton(
                icon = Icons.AutoMirrored.Rounded.ArrowBack,
                description = stringResource(R.string.action_back),
                enabled = true,
                onClick = onExit,
            )
            Spacer(Modifier.weight(1f))
            BrowserControlButton(
                icon = Icons.Rounded.Bookmarks,
                description = "书签与历史",
                enabled = true,
                onClick = onOpenBookmarksHistory,
            )
            BrowserOverflowMenu(
                snapshot = snapshot,
                isHttpPage = isHttpPage,
                actionPending = actionPending,
                desktopMode = desktopMode,
                adBlockEnabled = adBlockEnabled,
                darkWebEnabled = darkWebEnabled,
                searchEngineLabel = searchEngineLabel,
                onFinishTakeover = onFinishTakeover,
                onNewTab = onNewTab,
                onGoHome = onGoHome,
                onOpenBookmarksHistory = onOpenBookmarksHistory,
                onOpenReaderMode = onOpenReaderMode,
                onClipToKnowledgeBase = onClipToKnowledgeBase,
                onStartFindInPage = onStartFindInPage,
                onToggleAdBlock = onToggleAdBlock,
                onToggleDarkWeb = onToggleDarkWeb,
                onChooseSearchEngine = onChooseSearchEngine,
                onScanQr = onScanQr,
                onToggleDesktopMode = onToggleDesktopMode,
                onOpenExternal = onOpenExternal,
                onShowPageInfo = onShowPageInfo,
                onClosePage = onClosePage,
                onClearData = onClearData,
            )
            return
        }

        AnimatedVisibility(
            visible = !focused,
            enter = fadeIn() + expandHorizontally(),
            exit = fadeOut() + shrinkHorizontally(),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                BrowserControlButton(
                    icon = Icons.AutoMirrored.Rounded.ArrowBack,
                    description = stringResource(if (snapshot.canGoBack) R.string.browser_back else R.string.action_back),
                    enabled = true,
                    onClick = if (snapshot.canGoBack) onBack else onExit,
                )
                if (snapshot.canGoForward) {
                    BrowserControlButton(
                        icon = Icons.AutoMirrored.Rounded.ArrowForward,
                        description = stringResource(R.string.browser_forward),
                        enabled = true,
                        onClick = onForward,
                    )
                }
            }
        }
        Box(Modifier.weight(1f).padding(horizontal = 4.dp).height(42.dp).clip(smoothShape(21.dp))) {
            val tokens = LocalNexoDesignTokens.current
            if (tokens.skin.isGlass) {
                Box(Modifier.matchParentSize().nexoGlassSurface(cornerRadius = 21.dp, elevated = true))
            } else {
                Box(Modifier.matchParentSize().background(tokens.surfaceElevated, smoothShape(21.dp)))
            }
            Row(Modifier.fillMaxSize().padding(start = 10.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                if (isHttpPage && !focused) {
                    BrowserSiteFavicon(
                        url = snapshot.url,
                        title = snapshot.title,
                        size = 18.dp,
                        cornerRadius = 5.dp,
                    )
                    if (snapshot.url.startsWith("https://")) {
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = null,
                            modifier = Modifier.size(12.dp),
                            tint = colors.onSurfaceVariantSummary.copy(alpha = 0.72f),
                        )
                    }
                } else {
                    Icon(
                        imageVector = if (snapshot.url.startsWith("https://")) Icons.Rounded.Lock else Icons.Rounded.Language,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = colors.onSurfaceVariantSummary,
                    )
                }
                Spacer(Modifier.width(7.dp))
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (address.text.isEmpty()) {
                        Text(
                            text = addressLabel,
                            style = MiuixTheme.textStyles.body2,
                            color = colors.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = address,
                        onValueChange = onAddressChange,
                        singleLine = true,
                        textStyle = MiuixTheme.textStyles.body2.copy(color = colors.onSurface),
                        cursorBrush = SolidColor(colors.primary),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { onGo() }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(addressFocusRequester)
                            .semantics { contentDescription = addressLabel }
                            .onFocusChanged { onFocusChange(it.isFocused) },
                    )
                }
                if (focused) {
                    Box(
                        modifier = Modifier
                            .clip(smoothShape(10.dp))
                            .background(colors.primary.copy(alpha = 0.12f))
                            .clickable(onClick = onChooseSearchEngine)
                            .padding(horizontal = 7.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = searchEngineLabel,
                            style = MiuixTheme.textStyles.footnote2,
                            color = colors.primary,
                            maxLines = 1,
                        )
                    }
                }
                BrowserSubmitAction(
                    focused = focused,
                    canSubmit = address.text.isNotBlank(),
                    onGo = onGo,
                )
            }
        }
        AnimatedVisibility(
            visible = !focused,
            enter = fadeIn() + expandHorizontally(),
            exit = fadeOut() + shrinkHorizontally(),
        ) {
            BrowserRefreshButton(
                loading = snapshot.isLoading,
                enabled = !focused && (snapshot.isLoading || snapshot.available),
                onClick = onRefreshOrStop,
            )
        }
        BrowserOverflowMenu(
            snapshot = snapshot,
            isHttpPage = isHttpPage,
            actionPending = actionPending,
            desktopMode = desktopMode,
            adBlockEnabled = adBlockEnabled,
            darkWebEnabled = darkWebEnabled,
            searchEngineLabel = searchEngineLabel,
            onFinishTakeover = onFinishTakeover,
            onNewTab = onNewTab,
            onGoHome = onGoHome,
            onOpenBookmarksHistory = onOpenBookmarksHistory,
            onOpenReaderMode = onOpenReaderMode,
            onClipToKnowledgeBase = onClipToKnowledgeBase,
            onStartFindInPage = onStartFindInPage,
            onToggleAdBlock = onToggleAdBlock,
            onToggleDarkWeb = onToggleDarkWeb,
            onChooseSearchEngine = onChooseSearchEngine,
            onScanQr = onScanQr,
            onToggleDesktopMode = onToggleDesktopMode,
            onOpenExternal = onOpenExternal,
            onShowPageInfo = onShowPageInfo,
            onClosePage = onClosePage,
            onClearData = onClearData,
        )
    }
}

/** 紧凑横向多标签页条：展示真实站点图标、标题及 Console/Network 报错徽点。 */
@Composable
internal fun BrowserTabStrip(
    snapshot: BrowserSessionSnapshot,
    actionPending: Boolean,
    showDebugTelemetry: Boolean = false,
    onSelectTab: (String) -> Unit,
    onNewTab: () -> Unit,
    onCloseTab: (String) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoDesignTokens.current
    val tabs = snapshot.tabs.ifEmpty {
        listOf(
            BrowserTabSummary(
                tabId = snapshot.activeTabId,
                title = snapshot.title,
                url = snapshot.url,
                active = true,
                loading = snapshot.isLoading,
                consoleErrorCount = snapshot.consoleErrorCount,
                networkErrorCount = snapshot.networkErrorCount,
            ),
        )
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.forEachIndexed { index, tab ->
            val hasErrors = tab.consoleErrorCount > 0 || tab.networkErrorCount > 0
            val label = tab.title.ifBlank {
                runCatching { Uri.parse(tab.url).host }.getOrNull().orEmpty().ifBlank { "标签 ${index + 1}" }
            }
            val shape = smoothShape(14.dp)
            val bg = if (tab.active) colors.primary.copy(alpha = 0.14f) else tokens.surfaceElevated
            val borderColor = if (tab.active) colors.primary.copy(alpha = 0.45f) else colors.outline.copy(alpha = 0.25f)
            Row(
                modifier = Modifier
                    .height(30.dp)
                    .clip(shape)
                    .background(bg, shape)
                    .border(1.dp, borderColor, shape)
                    .clickable(enabled = !actionPending && !tab.active) { onSelectTab(tab.tabId) }
                    .padding(start = 8.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (tab.url.startsWith("http://") || tab.url.startsWith("https://")) {
                    BrowserSiteFavicon(
                        url = tab.url,
                        title = tab.title,
                        size = 15.dp,
                        cornerRadius = 4.dp,
                    )
                }
                if ((showDebugTelemetry && hasErrors) || tab.loading) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(if (showDebugTelemetry && hasErrors) colors.error else colors.primary),
                    )
                }
                Text(
                    text = label,
                    modifier = Modifier.widthIn(max = 128.dp),
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (tab.active) colors.primary else colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (tabs.size > 1 || tab.url.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .size(20.dp)
                            .clip(CircleShape)
                            .clickable(enabled = !actionPending) { onCloseTab(tab.tabId) }
                            .semantics { contentDescription = "关闭标签页 $label" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = null,
                            modifier = Modifier.size(13.dp),
                            tint = colors.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
        if (tabs.size < AgentBrowserSession.MAX_TABS) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(tokens.surfaceElevated, CircleShape)
                    .clickable(enabled = !actionPending, onClick = onNewTab)
                    .semantics { contentDescription = "新建标签页" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = colors.onSurface,
                )
            }
        }
    }
}

@Composable
private fun BrowserRefreshButton(
    loading: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val description = stringResource(if (loading) R.string.browser_stop_loading else R.string.browser_refresh)
    NexoCompactAction(
        text = "",
        icon = if (loading) Icons.Rounded.Close else Icons.Rounded.Refresh,
        enabled = enabled,
        modifier = Modifier.semantics { contentDescription = description },
        onClick = onClick,
    )
}

@Composable
private fun BrowserSubmitAction(
    focused: Boolean,
    canSubmit: Boolean,
    onGo: () -> Unit,
) {
    Box(modifier = Modifier.size(40.dp), contentAlignment = Alignment.Center) {
        AnimatedVisibility(
            visible = focused,
            enter = fadeIn() + slideInHorizontally { it / 2 },
            exit = fadeOut() + slideOutHorizontally { it / 2 },
        ) {
            BrowserControlButton(
                icon = Icons.AutoMirrored.Rounded.ArrowForward,
                description = stringResource(R.string.browser_search_or_address),
                enabled = focused && canSubmit,
                onClick = onGo,
                size = 40.dp,
            )
        }
    }
}

private data class BrowserQuickTile(
    val icon: ImageVector,
    val label: String,
    val active: Boolean = false,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

@Composable
private fun BrowserOverflowMenu(
    snapshot: BrowserSessionSnapshot,
    isHttpPage: Boolean,
    actionPending: Boolean,
    desktopMode: Boolean,
    adBlockEnabled: Boolean,
    darkWebEnabled: Boolean,
    searchEngineLabel: String,
    onFinishTakeover: () -> Unit,
    onNewTab: () -> Unit,
    onGoHome: () -> Unit,
    onOpenBookmarksHistory: () -> Unit,
    onOpenReaderMode: () -> Unit,
    onClipToKnowledgeBase: () -> Unit,
    onStartFindInPage: () -> Unit,
    onToggleAdBlock: () -> Unit,
    onToggleDarkWeb: () -> Unit,
    onChooseSearchEngine: () -> Unit,
    onScanQr: () -> Unit,
    onToggleDesktopMode: () -> Unit,
    onOpenExternal: () -> Unit,
    onShowPageInfo: () -> Unit,
    onClosePage: () -> Unit,
    onClearData: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val colors = MiuixTheme.colorScheme
    val themeTokens = LocalNexoThemeTokens.current

    fun dismissAndRun(action: () -> Unit) {
        expanded = false
        action()
    }

    Box {
        BrowserControlButton(
            icon = Icons.Rounded.MoreVert,
            description = stringResource(R.string.action_more),
            onClick = { expanded = true },
        )
        WindowListPopup(
            show = expanded,
            alignment = PopupPositionProvider.Align.End,
            onDismissRequest = { expanded = false },
            minWidth = 256.dp,
            cornerRadius = 18.dp,
        ) {
            val quickRow1 = listOf(
                BrowserQuickTile(
                    icon = Icons.Rounded.Add,
                    label = "新标签",
                    enabled = !actionPending && snapshot.tabs.size < AgentBrowserSession.MAX_TABS,
                    onClick = { dismissAndRun(onNewTab) },
                ),
                BrowserQuickTile(
                    icon = Icons.Rounded.Home,
                    label = "主页",
                    enabled = !actionPending,
                    onClick = { dismissAndRun(onGoHome) },
                ),
                BrowserQuickTile(
                    icon = Icons.Rounded.Shield,
                    label = "去广告",
                    active = adBlockEnabled,
                    onClick = { dismissAndRun(onToggleAdBlock) },
                ),
                BrowserQuickTile(
                    icon = Icons.Rounded.DarkMode,
                    label = "深色页",
                    active = darkWebEnabled,
                    onClick = { dismissAndRun(onToggleDarkWeb) },
                ),
            )
            val quickRow2 = listOf(
                BrowserQuickTile(
                    icon = Icons.Rounded.Computer,
                    label = "桌面版",
                    active = desktopMode,
                    enabled = !actionPending,
                    onClick = { dismissAndRun(onToggleDesktopMode) },
                ),
                BrowserQuickTile(
                    icon = Icons.Rounded.QrCodeScanner,
                    label = "扫一扫",
                    enabled = !actionPending,
                    onClick = { dismissAndRun(onScanQr) },
                ),
                BrowserQuickTile(
                    icon = Icons.Rounded.Bookmarks,
                    label = "书签",
                    onClick = { dismissAndRun(onOpenBookmarksHistory) },
                ),
                BrowserQuickTile(
                    icon = Icons.Rounded.FindInPage,
                    label = "查找",
                    enabled = isHttpPage,
                    onClick = { dismissAndRun(onStartFindInPage) },
                ),
            )

            Column(
                modifier = Modifier
                    .width(264.dp)
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(quickRow1, quickRow2).forEach { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        row.forEach { tile ->
                            val bg = when {
                                tile.active -> colors.primary.copy(alpha = 0.14f)
                                else -> colors.onSurface.copy(alpha = 0.05f)
                            }
                            val tint = when {
                                !tile.enabled -> colors.onSurfaceVariantSummary.copy(alpha = 0.38f)
                                tile.active -> colors.primary
                                else -> colors.onSurface
                            }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(smoothShape(12.dp))
                                    .background(bg)
                                    .clickable(enabled = tile.enabled, onClick = tile.onClick)
                                    .padding(vertical = 8.dp, horizontal = 2.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = tile.icon,
                                    contentDescription = tile.label,
                                    tint = tint,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = tile.label,
                                    style = MiuixTheme.textStyles.footnote2.copy(
                                        fontSize = 11.sp,
                                        fontWeight = if (tile.active) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                    color = tint,
                                    maxLines = 1,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(themeTokens.border.hairlineWidth)
                        .background(themeTokens.border.dividerColor),
                )

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (snapshot.isAgentTakeover) {
                        BrowserMenuActionRow(
                            icon = Icons.AutoMirrored.Rounded.ArrowBack,
                            label = stringResource(R.string.browser_finish_takeover),
                            highlight = true,
                            onClick = { dismissAndRun(onFinishTakeover) },
                        )
                    }
                    if (isHttpPage) {
                        BrowserMenuActionRow(
                            icon = Icons.AutoMirrored.Rounded.MenuBook,
                            label = "阅读模式",
                            enabled = !actionPending,
                            onClick = { dismissAndRun(onOpenReaderMode) },
                        )
                        BrowserMenuActionRow(
                            icon = Icons.Rounded.LibraryAdd,
                            label = "剪藏到知识库",
                            enabled = !actionPending,
                            onClick = { dismissAndRun(onClipToKnowledgeBase) },
                        )
                    }
                    BrowserMenuActionRow(
                        icon = Icons.Rounded.Search,
                        label = "搜索引擎：$searchEngineLabel",
                        onClick = { dismissAndRun(onChooseSearchEngine) },
                    )
                    if (isHttpPage) {
                        BrowserMenuActionRow(
                            icon = Icons.AutoMirrored.Rounded.OpenInNew,
                            label = stringResource(R.string.browser_open_external),
                            onClick = { dismissAndRun(onOpenExternal) },
                        )
                    }
                    BrowserMenuActionRow(
                        icon = Icons.Rounded.Info,
                        label = "页面信息 / 调试",
                        onClick = { dismissAndRun(onShowPageInfo) },
                    )
                    if (snapshot.available) {
                        BrowserMenuActionRow(
                            icon = Icons.Rounded.Close,
                            label = stringResource(R.string.browser_close_page),
                            enabled = !actionPending,
                            onClick = { dismissAndRun(onClosePage) },
                        )
                    }
                    BrowserMenuActionRow(
                        icon = Icons.Rounded.DeleteSweep,
                        label = stringResource(R.string.browser_clear_shared_data),
                        destructive = true,
                        enabled = !actionPending,
                        onClick = { dismissAndRun(onClearData) },
                    )
                }
            }
        }
    }
}

@Composable
private fun BrowserMenuActionRow(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    highlight: Boolean = false,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val tint = when {
        !enabled -> colors.onSurfaceVariantSummary.copy(alpha = 0.40f)
        destructive -> colors.error
        highlight -> colors.primary
        else -> colors.onSurface
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(smoothShape(10.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(17.dp),
        )
        Text(
            text = label,
            style = MiuixTheme.textStyles.body2.copy(
                fontWeight = if (highlight) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun BrowserControlButton(
    icon: ImageVector,
    description: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
    size: Dp = 42.dp,
) {
    NexoCompactAction(
        text = "",
        icon = icon,
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(size).semantics { contentDescription = description },
    )
}
