package io.github.zhh_lgtm.nexo.ui.browser

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

data class BrowserShortcutUi(
    val id: String,
    val title: String,
    val url: String,
)

data class BrowserHistoryRowUi(
    val title: String,
    val url: String,
    val host: String,
)

data class BrowserSuggestionRowUi(
    val title: String,
    val url: String,
)

/**
 * Clean, distraction-free mobile browser start page:
 * minimal brand header + single omnibox pill + 4-column speed dial + compact recent history.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MinimalBrowserStartPage(
    searchEngineLabel: String,
    address: TextFieldValue,
    onAddressChange: (TextFieldValue) -> Unit,
    onFocusChange: (Boolean) -> Unit,
    addressFocusRequester: FocusRequester,
    suggestions: List<BrowserSuggestionRowUi>,
    shortcuts: List<BrowserShortcutUi>,
    recentHistory: List<BrowserHistoryRowUi>,
    onGo: () -> Unit,
    onChooseSearchEngine: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onAddBookmark: () -> Unit,
    onLongPressShortcut: (BrowserShortcutUi) -> Unit,
    onOpenBookmarksHistory: () -> Unit,
    onScanQr: () -> Unit,
    renderFavicon: @Composable (url: String, title: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    val pillShape = RoundedCornerShape(24.dp)
    val cardShape = RoundedCornerShape(16.dp)

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        // 1. Minimalist Centered Brand + Single Omnibox
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(colors.primary.copy(alpha = 0.13f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(NexoIcons.Public, contentDescription = null, tint = colors.primary, modifier = Modifier.size(21.dp))
                }
                Text(
                    text = "Nexo 浏览器",
                    style = MiuixTheme.textStyles.title2,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(pillShape)
                    .background(tokens.surface.nestedWell, pillShape)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .height(32.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(colors.primary.copy(alpha = 0.10f))
                        .clickable(role = Role.Button, onClick = onChooseSearchEngine)
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    NexoSingleLineText(
                        text = searchEngineLabel,
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.primary,
                        fontWeight = FontWeight.Medium,
                    )
                    Icon(NexoIcons.KeyboardArrowDown, contentDescription = "切换搜索引擎", tint = colors.primary, modifier = Modifier.size(14.dp))
                }

                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (address.text.isEmpty()) {
                        NexoSingleLineText(
                            text = "搜索内容或输入网址…",
                            style = MiuixTheme.textStyles.body2,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    @Suppress("DEPRECATION")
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
                            .onFocusChanged { onFocusChange(it.isFocused) },
                    )
                }

                if (address.text.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(colors.primary)
                            .clickable(role = Role.Button, onClick = onGo),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(NexoIcons.MirroredArrowForward, contentDescription = "前往", tint = colors.onPrimary, modifier = Modifier.size(16.dp))
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onScanQr),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(NexoIcons.QrCodeScanner, contentDescription = "扫二维码", tint = colors.onSurfaceVariantSummary, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }

        // 2. Inline Suggestions when typing
        if (suggestions.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(tokens.surface.cardElevated, cardShape)
                    .border(tokens.border.hairlineWidth, tokens.border.hairlineColor, cardShape),
            ) {
                suggestions.take(5).forEachIndexed { index, item ->
                    if (index > 0) NexoHairlineDivider(startInset = 14.dp, endInset = 14.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenUrl(item.url) }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(NexoIcons.Search, contentDescription = null, tint = colors.onSurfaceVariantSummary, modifier = Modifier.size(16.dp))
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            NexoSingleLineText(item.title.ifBlank { item.url }, style = MiuixTheme.textStyles.body2, color = colors.onSurface)
                            NexoSingleLineText(item.url, style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                        }
                    }
                }
            }
        }

        // 3. 4-Column Speed Dial Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .background(tokens.surface.cardElevated, cardShape)
                .border(tokens.border.hairlineWidth, tokens.border.hairlineColor, cardShape)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "快速访问",
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurfaceVariantSummary,
                    modifier = Modifier.weight(1f),
                )
                NexoSingleLineText(
                    text = "管理书签",
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button, onClick = onOpenBookmarksHistory)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
            val tiles: List<BrowserShortcutUi?> = shortcuts.take(7) + listOf(null)
            tiles.chunked(4).forEach { rowTiles ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    rowTiles.forEach { tile ->
                        if (tile != null) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .combinedClickable(
                                        onClick = { onOpenUrl(tile.url) },
                                        onLongClick = { onLongPressShortcut(tile) },
                                    )
                                    .padding(vertical = 8.dp, horizontal = 4.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(42.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(tokens.surface.nestedWell),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    renderFavicon(tile.url, tile.title)
                                }
                                NexoSingleLineText(
                                    text = tile.title,
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = colors.onSurface,
                                )
                            }
                        } else {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(role = Role.Button, onClick = onAddBookmark)
                                    .padding(vertical = 8.dp, horizontal = 4.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(42.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(colors.primary.copy(alpha = 0.09f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(NexoIcons.Add, contentDescription = "添加快捷方式", tint = colors.primary, modifier = Modifier.size(20.dp))
                                }
                                NexoSingleLineText(
                                    text = "添加",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = colors.primary,
                                )
                            }
                        }
                    }
                    repeat(4 - rowTiles.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }

        // 4. Compact Recent History Card
        if (recentHistory.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(tokens.surface.cardElevated, cardShape)
                    .border(tokens.border.hairlineWidth, tokens.border.hairlineColor, cardShape)
                    .padding(vertical = 10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "最近浏览",
                        style = MiuixTheme.textStyles.footnote1,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurfaceVariantSummary,
                        modifier = Modifier.weight(1f),
                    )
                    NexoSingleLineText(
                        text = "全部历史",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(role = Role.Button, onClick = onOpenBookmarksHistory)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                recentHistory.take(5).forEachIndexed { index, entry ->
                    if (index > 0) NexoHairlineDivider(startInset = 50.dp, endInset = 14.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenUrl(entry.url) }
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(tokens.surface.nestedWell),
                            contentAlignment = Alignment.Center,
                        ) {
                            renderFavicon(entry.url, entry.title)
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            NexoSingleLineText(entry.title.ifBlank { entry.host }, style = MiuixTheme.textStyles.body2, color = colors.onSurface)
                            NexoSingleLineText(entry.host.ifBlank { entry.url }, style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                        }
                        Icon(NexoIcons.ChevronRight, contentDescription = null, tint = colors.onSurfaceVariantSummary.copy(alpha = 0.55f), modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}
