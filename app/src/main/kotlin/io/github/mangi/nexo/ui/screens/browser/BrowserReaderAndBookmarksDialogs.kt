package io.github.mangi.nexo.ui.screens.browser

import io.github.mangi.nexo.agent.browser.BrowserLibraryState
import io.github.mangi.nexo.agent.browser.BrowserSuggestion
import io.github.mangi.nexo.agent.browser.BrowserBookmark
import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FindInPage
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.LibraryAdd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.mangi.nexo.ui.markdown.MarkdownTone
import io.github.mangi.nexo.ui.markdown.StaticMarkdown
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun BrowserOmniboxSuggestions(
    suggestions: List<BrowserSuggestion>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (suggestions.isEmpty()) return
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoDesignTokens.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(smoothShape(16.dp))
            .then(
                if (tokens.skin.isGlass) {
                    Modifier.nexoGlassSurface(cornerRadius = 16.dp, elevated = true)
                } else {
                    Modifier
                        .background(tokens.surfaceElevated, smoothShape(16.dp))
                        .border(1.dp, colors.outline.copy(alpha = 0.2f), smoothShape(16.dp))
                },
            )
            .padding(vertical = 4.dp),
    ) {
        suggestions.forEach { item ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onSelect(item.url) }
                    .padding(horizontal = 14.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BrowserSiteFavicon(
                    url = item.url,
                    title = item.title,
                    size = 24.dp,
                    cornerRadius = 6.dp,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = item.title,
                        style = MiuixTheme.textStyles.body2,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = item.url,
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

@Composable
internal fun BrowserFindInPageBar(
    query: String,
    activeMatch: Int,
    totalMatches: Int,
    onQueryChange: (String) -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoDesignTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(smoothShape(14.dp))
            .background(tokens.surfaceElevated, smoothShape(14.dp))
            .border(1.dp, colors.outline.copy(alpha = 0.22f), smoothShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) {
                Text(
                    text = "在网页内查找关键词…",
                    style = MiuixTheme.textStyles.body2,
                    color = colors.onSurfaceVariantSummary,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = MiuixTheme.textStyles.body2.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Text(
            text = if (query.isBlank()) "0/0" else "$activeMatch/$totalMatches",
            style = MiuixTheme.textStyles.footnote2,
            color = colors.onSurfaceVariantSummary,
        )
        NexoCompactAction(text = "", icon = Icons.Rounded.KeyboardArrowUp, enabled = totalMatches > 0, onClick = onPrev)
        NexoCompactAction(text = "", icon = Icons.Rounded.KeyboardArrowDown, enabled = totalMatches > 0, onClick = onNext)
        NexoCompactAction(text = "", icon = Icons.Rounded.Close, onClick = onClose)
    }
}

@Composable
internal fun BrowserPageActionBar(
    isBookmarked: Boolean,
    busy: Boolean,
    onHome: () -> Unit,
    onToggleBookmark: () -> Unit,
    onReaderMode: () -> Unit,
    onClipToKb: () -> Unit,
    onAskNexo: () -> Unit,
    onFindInPage: () -> Unit,
) {
    val tokens = LocalNexoDesignTokens.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        if (tokens.skin.isGlass) {
            Box(Modifier.matchParentSize().nexoGlassSurface(cornerRadius = 20.dp, elevated = true))
        } else {
            Box(Modifier.matchParentSize().background(tokens.surfaceElevated, smoothShape(20.dp)))
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NexoCompactAction(
                text = "主页",
                icon = Icons.Rounded.Home,
                enabled = !busy,
                onClick = onHome,
            )
            NexoCompactAction(
                text = if (isBookmarked) "已收藏" else "收藏",
                icon = if (isBookmarked) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                selected = isBookmarked,
                enabled = !busy,
                onClick = onToggleBookmark,
            )
            NexoCompactAction(
                text = "阅读",
                icon = Icons.AutoMirrored.Rounded.MenuBook,
                enabled = !busy,
                onClick = onReaderMode,
            )
            NexoCompactAction(
                text = "剪藏",
                icon = Icons.Rounded.LibraryAdd,
                enabled = !busy,
                onClick = onClipToKb,
            )
            NexoCompactAction(
                text = "问 Nexo",
                icon = Icons.Rounded.AutoAwesome,
                selected = true,
                enabled = !busy,
                onClick = onAskNexo,
            )
            NexoCompactAction(
                text = "查找",
                icon = Icons.Rounded.FindInPage,
                enabled = !busy,
                onClick = onFindInPage,
            )
        }
    }
}

@Composable
internal fun BrowserReaderDialog(
    title: String,
    url: String,
    markdown: String,
    onClipToKb: () -> Unit,
    onAskNexo: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    NexoWindowDialog(
        show = true,
        title = title.ifBlank { "阅读模式" },
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = url,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                StaticMarkdown(
                    content = markdown.ifBlank { "未能从当前页面提取到正文内容。" }.take(28_000),
                    tone = MarkdownTone.Answer,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NexoCompactAction(text = "剪藏到知识库", icon = Icons.Rounded.LibraryAdd, selected = true, onClick = onClipToKb)
                NexoCompactAction(text = "问 Nexo", icon = Icons.Rounded.AutoAwesome, onClick = onAskNexo)
                NexoCompactAction(
                    text = "复制正文",
                    onClick = {
                        val cm = context.getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText(title, markdown))
                        Toast.makeText(context, "已复制正文", Toast.LENGTH_SHORT).show()
                    },
                )
            }
            MiuixDialogActions(
                confirmText = "关闭",
                cancelText = null,
                onCancel = onDismiss,
                onConfirm = onDismiss,
            )
        }
    }
}

@Composable
internal fun BrowserBookmarksHistoryDialog(
    library: BrowserLibraryState,
    onOpenUrl: (String) -> Unit,
    onAddBookmark: (url: String, title: String) -> Unit,
    onRemoveBookmark: (BrowserBookmark) -> Unit,
    onClearHistory: () -> Unit,
    onDismiss: () -> Unit,
) {
    var tab by remember { mutableIntStateOf(0) }
    var filter by remember { mutableStateOf("") }
    var showAddForm by remember { mutableStateOf(false) }
    var newTitle by remember { mutableStateOf("") }
    var newUrl by remember { mutableStateOf("https://") }
    val colors = MiuixTheme.colorScheme

    NexoWindowDialog(
        show = true,
        title = "书签与浏览历史",
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NexoChoiceChip(text = "书签 (${library.bookmarks.size})", selected = tab == 0, onClick = { tab = 0 })
                NexoChoiceChip(text = "历史 (${library.history.size})", selected = tab == 1, onClick = { tab = 1 })
                if (tab == 0) {
                    NexoChoiceChip(text = "+ 新增", selected = showAddForm, onClick = { showAddForm = !showAddForm })
                } else if (library.history.isNotEmpty()) {
                    NexoChoiceChip(text = "清空历史", selected = false, onClick = onClearHistory)
                }
            }
            if (showAddForm && tab == 0) {
                TextField(value = newTitle, onValueChange = { newTitle = it }, label = "网站名称", singleLine = true)
                TextField(value = newUrl, onValueChange = { newUrl = it }, label = "网址 (https://...)", singleLine = true)
                MiuixDialogActions(
                    confirmText = "保存书签",
                    cancelText = "取消",
                    confirmEnabled = newUrl.trim().startsWith("http"),
                    onCancel = { showAddForm = false },
                    onConfirm = {
                        onAddBookmark(newUrl.trim(), newTitle.trim())
                        newTitle = ""
                        newUrl = "https://"
                        showAddForm = false
                    },
                )
            } else {
                TextField(value = filter, onValueChange = { filter = it }, label = "筛选书签或历史…", singleLine = true)
                val needle = filter.trim().lowercase()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (tab == 0) {
                        val items = library.bookmarks.filter {
                            needle.isEmpty() || it.title.lowercase().contains(needle) || it.url.lowercase().contains(needle)
                        }
                        if (items.isEmpty()) {
                            Text("暂无匹配书签", style = MiuixTheme.textStyles.body2, color = colors.onSurfaceVariantSummary)
                        } else {
                            items.forEach { bm ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(smoothShape(10.dp))
                                        .clickable {
                                            onDismiss()
                                            onOpenUrl(bm.url)
                                        }
                                        .padding(horizontal = 8.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    BrowserSiteFavicon(
                                        url = bm.url,
                                        title = bm.title,
                                        size = 28.dp,
                                        cornerRadius = 8.dp,
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(bm.title, style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(bm.url, style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(30.dp)
                                            .clip(smoothShape(8.dp))
                                            .clickable { onRemoveBookmark(bm) },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除", tint = colors.onSurfaceVariantSummary, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    } else {
                        val items = library.history.filter {
                            needle.isEmpty() || it.title.lowercase().contains(needle) || it.url.lowercase().contains(needle)
                        }
                        if (items.isEmpty()) {
                            Text("暂无浏览历史", style = MiuixTheme.textStyles.body2, color = colors.onSurfaceVariantSummary)
                        } else {
                            items.take(80).forEach { entry ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(smoothShape(10.dp))
                                        .clickable {
                                            onDismiss()
                                            onOpenUrl(entry.url)
                                        }
                                        .padding(horizontal = 8.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    BrowserSiteFavicon(
                                        url = entry.url,
                                        title = entry.title,
                                        size = 26.dp,
                                        cornerRadius = 7.dp,
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(entry.title, style = MiuixTheme.textStyles.body2, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(entry.url, style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }
                MiuixDialogActions(confirmText = "关闭", cancelText = null, onCancel = onDismiss, onConfirm = onDismiss)
            }
        }
    }
}
