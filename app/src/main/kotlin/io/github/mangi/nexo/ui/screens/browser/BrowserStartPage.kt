package io.github.mangi.nexo.ui.screens.browser

import io.github.mangi.nexo.agent.browser.BrowserLibraryState
import io.github.mangi.nexo.agent.browser.BrowserSearchEngine
import io.github.mangi.nexo.agent.browser.BrowserSuggestion
import io.github.mangi.nexo.agent.browser.BrowserBookmark
import android.net.Uri
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bookmarks
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import io.github.mangi.nexo.ui.components.smoothShape
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Flagship native Browser Start Page with a single interactive omnibox, real site favicons,
 * quick utility toggles, editable Speed Dial tiles, and recent history.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun BrowserStartPage(
    library: BrowserLibraryState,
    searchEngine: BrowserSearchEngine,
    address: TextFieldValue,
    onAddressChange: (TextFieldValue) -> Unit,
    onFocusChange: (Boolean) -> Unit,
    addressFocusRequester: FocusRequester,
    suggestions: List<BrowserSuggestion>,
    adBlockEnabled: Boolean,
    darkWebEnabled: Boolean,
    onGo: () -> Unit,
    onChooseSearchEngine: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onAddBookmark: () -> Unit,
    onManageBookmark: (BrowserBookmark) -> Unit,
    onOpenBookmarksHistory: () -> Unit,
    onScanQr: () -> Unit,
    onToggleAdBlock: () -> Unit,
    onToggleDarkWeb: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoDesignTokens.current
    val engineHomeUrl = "${searchEngine.scheme}://${searchEngine.authority}/"

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // 1. Minimalist Brand Hero + Single Interactive Omnibox
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(colors.primary.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Public,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Text(
                    text = "Nexo 浏览器",
                    style = MiuixTheme.textStyles.title3,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .then(
                        if (tokens.skin.isGlass) {
                            Modifier.nexoGlassSurface(cornerRadius = 25.dp, elevated = true)
                        } else {
                            Modifier
                                .clip(smoothShape(25.dp))
                                .background(tokens.surfaceElevated, smoothShape(25.dp))
                                .border(1.dp, colors.outline.copy(alpha = 0.16f), smoothShape(25.dp))
                        },
                    )
                    .padding(start = 8.dp, end = 8.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // Search Engine Picker Chip with real favicon
                    Row(
                        modifier = Modifier
                            .height(34.dp)
                            .clip(smoothShape(17.dp))
                            .background(colors.primary.copy(alpha = 0.10f))
                            .clickable(onClick = onChooseSearchEngine)
                            .padding(start = 8.dp, end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        BrowserSiteFavicon(
                            url = engineHomeUrl,
                            title = searchEngine.label,
                            size = 16.dp,
                            cornerRadius = 4.dp,
                        )
                        Text(
                            text = searchEngine.label,
                            style = MiuixTheme.textStyles.footnote2,
                            color = colors.primary,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                        )
                        Icon(
                            imageVector = Icons.Rounded.KeyboardArrowDown,
                            contentDescription = "切换搜索引擎",
                            tint = colors.primary,
                            modifier = Modifier.size(14.dp),
                        )
                    }

                    // Direct Interactive Search/URL Input
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (address.text.isEmpty()) {
                            Text(
                                text = "搜索内容或输入网址…",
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
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Text,
                                imeAction = ImeAction.Go,
                            ),
                            keyboardActions = KeyboardActions(onGo = { onGo() }),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(addressFocusRequester)
                                .onFocusChanged { onFocusChange(it.isFocused) },
                        )
                    }

                    if (address.text.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .clickable { onAddressChange(TextFieldValue("")) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "清除输入",
                                tint = colors.onSurfaceVariantSummary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(colors.primary)
                                .clickable(onClick = onGo),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                                contentDescription = "前往",
                                tint = colors.onPrimary,
                                modifier = Modifier.size(17.dp),
                            )
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .clickable(onClick = onScanQr),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.QrCodeScanner,
                                contentDescription = "扫二维码",
                                tint = colors.onSurfaceVariantSummary,
                                modifier = Modifier.size(19.dp),
                            )
                        }
                    }
                }
            }
        }

        if (suggestions.isNotEmpty()) {
            BrowserOmniboxSuggestions(
                suggestions = suggestions,
                onSelect = onOpenUrl,
                modifier = Modifier.padding(horizontal = 0.dp),
            )
        }

        // 2. Quick Feature Chips
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NexoChoiceChip(
                text = "书签与历史",
                selected = false,
                onClick = onOpenBookmarksHistory,
            )
            NexoChoiceChip(
                text = "扫二维码",
                selected = false,
                onClick = onScanQr,
            )
            NexoChoiceChip(
                text = if (adBlockEnabled) "广告拦截：开" else "广告拦截：关",
                selected = adBlockEnabled,
                onClick = onToggleAdBlock,
            )
            NexoChoiceChip(
                text = if (darkWebEnabled) "网页深色：开" else "网页深色：关",
                selected = darkWebEnabled,
                onClick = onToggleDarkWeb,
            )
        }

        // 3. Speed Dial Bookmarks Grid (4 per row with real cached favicons)
        NexoSettingsCard(Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Bookmarks,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "快速访问",
                        style = MiuixTheme.textStyles.body2,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "长按可编辑或移除",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                    )
                }

                val tiles = library.bookmarks.take(11)
                val rows = (tiles + listOf<BrowserBookmark?>(null)).chunked(4)
                rows.forEach { rowItems ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowItems.forEach { item ->
                            if (item == null) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(smoothShape(14.dp))
                                        .clickable(onClick = onAddBookmark)
                                        .padding(vertical = 8.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(46.dp)
                                            .clip(smoothShape(15.dp))
                                            .background(colors.primary.copy(alpha = 0.10f))
                                            .border(0.5.dp, colors.primary.copy(alpha = 0.22f), smoothShape(15.dp)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Add,
                                            contentDescription = "添加快捷方式",
                                            tint = colors.primary,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                    Text(
                                        text = "添加",
                                        style = MiuixTheme.textStyles.footnote2,
                                        color = colors.onSurfaceVariantSummary,
                                        maxLines = 1,
                                    )
                                }
                            } else {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(smoothShape(14.dp))
                                        .combinedClickable(
                                            onClick = { onOpenUrl(item.url) },
                                            onLongClick = { onManageBookmark(item) },
                                        )
                                        .padding(vertical = 8.dp, horizontal = 2.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    BrowserSiteFavicon(
                                        url = item.url,
                                        title = item.title,
                                        size = 46.dp,
                                        cornerRadius = 15.dp,
                                        tileStyle = true,
                                    )
                                    Text(
                                        text = item.title,
                                        style = MiuixTheme.textStyles.footnote2,
                                        color = colors.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                        }
                        repeat(4 - rowItems.size) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        // 4. Recent History Section with site favicons
        if (library.history.isNotEmpty()) {
            NexoSettingsCard(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.History,
                            contentDescription = null,
                            tint = colors.primary,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "最近访问",
                            style = MiuixTheme.textStyles.body2,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "全部",
                            style = MiuixTheme.textStyles.footnote1,
                            color = colors.primary,
                            modifier = Modifier
                                .clip(smoothShape(8.dp))
                                .clickable(onClick = onOpenBookmarksHistory)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    library.history.take(5).forEach { entry ->
                        val host = runCatching { Uri.parse(entry.url).host }.getOrNull().orEmpty().ifBlank { entry.url }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(smoothShape(10.dp))
                                .clickable { onOpenUrl(entry.url) }
                                .padding(horizontal = 6.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            BrowserSiteFavicon(
                                url = entry.url,
                                title = entry.title,
                                size = 28.dp,
                                cornerRadius = 8.dp,
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = entry.title,
                                    style = MiuixTheme.textStyles.body2,
                                    color = colors.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = host,
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = colors.onSurfaceVariantSummary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Subtle AI & reader capability footer
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.AutoAwesome,
                contentDescription = null,
                tint = colors.primary.copy(alpha = 0.85f),
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = "浏览任意网页时可一键开启阅读模式、剪藏到知识库或直接问 Nexo",
                style = MiuixTheme.textStyles.footnote2,
                color = colors.onSurfaceVariantSummary,
            )
        }
        Spacer(Modifier.height(12.dp))
    }
}
