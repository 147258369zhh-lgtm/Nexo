package io.github.zhh_lgtm.nexo.ui.browser

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoFloatingDialog
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

data class BrowserTabItemUi(
    val id: String,
    val title: String,
    val host: String,
    val active: Boolean,
)

data class BrowserMoreActionUi(
    val label: String,
    val icon: ImageVector,
    val active: Boolean = false,
    val enabled: Boolean = true,
    val destructive: Boolean = false,
    val onClick: () -> Unit,
)

/**
 * Minimalist single-row mobile browser top bar (48dp) with centered domain/omnibox pill,
 * integrated progress hairline, and zero redundant title/navigation chrome.
 */
@Composable
fun MinimalBrowserTopBar(
    address: TextFieldValue,
    onAddressChange: (TextFieldValue) -> Unit,
    focused: Boolean,
    onFocusChange: (Boolean) -> Unit,
    isSecure: Boolean,
    isLoading: Boolean,
    progress: Int,
    searchEngineLabel: String,
    addressFocusRequester: FocusRequester,
    onExit: () -> Unit,
    onGo: () -> Unit,
    onRefreshOrStop: () -> Unit,
    onChooseSearchEngine: () -> Unit,
    onShowPageInfo: () -> Unit,
    leadingFavicon: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    val pillShape = RoundedCornerShape(20.dp)

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (!focused) {
                BrowserCircleButton(
                    icon = NexoIcons.Close,
                    description = "关闭浏览器",
                    onClick = onExit,
                )
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(38.dp)
                    .clip(pillShape)
                    .background(tokens.surface.nestedWell, pillShape)
                    .padding(start = 10.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (leadingFavicon != null && !focused) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(role = Role.Button, onClick = onShowPageInfo),
                        contentAlignment = Alignment.Center,
                    ) {
                        leadingFavicon()
                    }
                } else {
                    Icon(
                        imageVector = if (isSecure) NexoIcons.Lock else NexoIcons.Language,
                        contentDescription = null,
                        tint = if (isSecure) colors.primary else colors.onSurfaceVariantSummary,
                        modifier = Modifier
                            .size(15.dp)
                            .clickable(role = Role.Button, onClick = onShowPageInfo),
                    )
                }

                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (address.text.isEmpty()) {
                        NexoSingleLineText(
                            text = "搜索或输入网址",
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
                            .semantics { contentDescription = "搜索或输入网址" }
                            .onFocusChanged { onFocusChange(it.isFocused) },
                    )
                }

                if (focused) {
                    if (address.text.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(CircleShape)
                                .clickable(role = Role.Button) { onAddressChange(TextFieldValue("")) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(NexoIcons.Close, contentDescription = "清除", tint = colors.onSurfaceVariantSummary, modifier = Modifier.size(14.dp))
                        }
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.primary.copy(alpha = 0.12f))
                            .clickable(role = Role.Button, onClick = onChooseSearchEngine)
                            .padding(horizontal = 7.dp, vertical = 3.dp),
                    ) {
                        NexoSingleLineText(searchEngineLabel, style = MiuixTheme.textStyles.footnote2, color = colors.primary)
                    }
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(if (address.text.isNotBlank()) colors.primary else tokens.surface.nestedWell)
                            .clickable(enabled = address.text.isNotBlank(), role = Role.Button, onClick = onGo),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = NexoIcons.MirroredArrowForward,
                            contentDescription = "前往",
                            tint = if (address.text.isNotBlank()) colors.onPrimary else colors.onSurfaceVariantSummary,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onRefreshOrStop),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (isLoading) NexoIcons.Close else NexoIcons.Refresh,
                            contentDescription = if (isLoading) "停止加载" else "刷新",
                            tint = colors.onSurfaceVariantSummary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
        // Integrated 2dp progress hairline directly below the address bar
        Box(modifier = Modifier.fillMaxWidth().height(2.dp)) {
            if (isLoading) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress.coerceIn(5, 100) / 100f)
                        .fillMaxHeight()
                        .background(colors.primary),
                )
            } else {
                NexoHairlineDivider()
            }
        }
    }
}

/**
 * Flagship 5-slot thumb-reachable bottom bar (52dp):
 * Back · Forward · Ask Nexo AI pill · Tab Counter [N] · More (...)
 */
@Composable
fun MinimalBrowserBottomBar(
    canGoBack: Boolean,
    canGoForward: Boolean,
    canAskNexo: Boolean,
    tabCount: Int,
    onBack: () -> Unit,
    onForward: () -> Unit,
    onAskNexo: () -> Unit,
    onOpenTabs: () -> Unit,
    onOpenMore: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current

    Column(modifier = modifier.fillMaxWidth()) {
        NexoHairlineDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .background(if (tokens.isGlass) tokens.surface.overlay else tokens.surface.cardElevated)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            BrowserNavSlot(
                icon = NexoIcons.MirroredArrowBack,
                description = "后退",
                enabled = canGoBack,
                onClick = onBack,
            )
            BrowserNavSlot(
                icon = NexoIcons.MirroredArrowForward,
                description = "前进",
                enabled = canGoForward,
                onClick = onForward,
            )
            // Centerpiece AI Pill
            val aiShape = RoundedCornerShape(18.dp)
            Row(
                modifier = Modifier
                    .height(34.dp)
                    .clip(aiShape)
                    .background(
                        if (canAskNexo) colors.primary.copy(alpha = 0.13f)
                        else tokens.surface.nestedWell,
                        aiShape,
                    )
                    .border(
                        tokens.border.hairlineWidth,
                        if (canAskNexo) colors.primary.copy(alpha = 0.30f) else tokens.border.hairlineColor,
                        aiShape,
                    )
                    .clickable(enabled = canAskNexo, role = Role.Button, onClick = onAskNexo)
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = NexoIcons.AutoAwesome,
                    contentDescription = null,
                    tint = if (canAskNexo) colors.primary else colors.onSurfaceVariantSummary.copy(alpha = 0.45f),
                    modifier = Modifier.size(15.dp),
                )
                NexoSingleLineText(
                    text = "问 Nexo",
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = FontWeight.SemiBold,
                    color = if (canAskNexo) colors.primary else colors.onSurfaceVariantSummary.copy(alpha = 0.45f),
                )
            }
            // Tab Count Badge [N]
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onOpenTabs)
                    .semantics { contentDescription = "标签页（$tabCount）" },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .border(1.5.dp, colors.onSurface.copy(alpha = 0.78f), RoundedCornerShape(6.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = tabCount.coerceAtLeast(1).toString(),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.onSurface,
                        maxLines = 1,
                    )
                }
            }
            BrowserNavSlot(
                icon = NexoIcons.MoreHoriz,
                description = "更多功能",
                enabled = true,
                onClick = onOpenMore,
            )
        }
    }
}

@Composable
fun MinimalBrowserTabsDialog(
    tabs: List<BrowserTabItemUi>,
    busy: Boolean,
    onSelectTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onNewTab: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    NexoFloatingDialog(onDismissRequest = onDismiss, cornerRadius = 20.dp, contentPadding = 16.dp) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "标签页 (${tabs.size})",
                style = MiuixTheme.textStyles.title3,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.primary)
                    .clickable(enabled = !busy, role = Role.Button) {
                        onDismiss()
                        onNewTab()
                    }
                    .padding(horizontal = 12.dp, vertical = 7.dp),
            ) {
                NexoSingleLineText("+ 新标签", style = MiuixTheme.textStyles.footnote1, color = colors.onPrimary, fontWeight = FontWeight.Medium)
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(tabs, key = { it.id }) { tab ->
                val shape = RoundedCornerShape(12.dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(if (tab.active) colors.primary.copy(alpha = 0.11f) else tokens.surface.nestedWell, shape)
                        .border(
                            0.5.dp,
                            if (tab.active) colors.primary.copy(alpha = 0.42f) else tokens.border.hairlineColor,
                            shape,
                        )
                        .clickable(enabled = !busy) {
                            onDismiss()
                            onSelectTab(tab.id)
                        }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = NexoIcons.Public,
                        contentDescription = null,
                        tint = if (tab.active) colors.primary else colors.onSurfaceVariantSummary,
                        modifier = Modifier.size(18.dp),
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = tab.title.ifBlank { "新标签页" },
                            style = MiuixTheme.textStyles.body2,
                            fontWeight = if (tab.active) FontWeight.SemiBold else FontWeight.Medium,
                            color = colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (tab.host.isNotBlank()) {
                            NexoSingleLineText(
                                text = tab.host,
                                style = MiuixTheme.textStyles.footnote2,
                                color = colors.onSurfaceVariantSummary,
                            )
                        }
                    }
                    if (tabs.size > 1) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .clickable(enabled = !busy, role = Role.Button) { onCloseTab(tab.id) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(NexoIcons.Close, contentDescription = "关闭标签", tint = colors.onSurfaceVariantSummary, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun MinimalBrowserMoreDialog(
    actions: List<BrowserMoreActionUi>,
    onDismiss: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    NexoFloatingDialog(onDismissRequest = onDismiss, cornerRadius = 20.dp, contentPadding = 16.dp) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "浏览器工具箱",
                style = MiuixTheme.textStyles.title3,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(tokens.surface.nestedWell)
                    .clickable(role = Role.Button, onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(NexoIcons.Close, contentDescription = "关闭", tint = colors.onSurfaceVariantSummary, modifier = Modifier.size(15.dp))
            }
        }
        val rows = actions.chunked(4)
        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            rows.forEach { rowItems ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    rowItems.forEach { item ->
                        val tileShape = RoundedCornerShape(14.dp)
                        val tint = when {
                            item.destructive -> colors.error
                            item.active -> colors.primary
                            !item.enabled -> colors.onSurfaceVariantSummary.copy(alpha = 0.42f)
                            else -> colors.onSurface
                        }
                        val bg = when {
                            item.destructive -> colors.error.copy(alpha = 0.09f)
                            item.active -> colors.primary.copy(alpha = 0.13f)
                            else -> tokens.surface.nestedWell
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(tileShape)
                                .background(bg, tileShape)
                                .border(
                                    tokens.border.hairlineWidth,
                                    if (item.active) colors.primary.copy(alpha = 0.35f) else tokens.border.hairlineColor,
                                    tileShape,
                                )
                                .clickable(enabled = item.enabled, role = Role.Button) {
                                    onDismiss()
                                    item.onClick()
                                }
                                .padding(horizontal = 4.dp, vertical = 11.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(item.icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
                            NexoSingleLineText(
                                text = item.label,
                                style = MiuixTheme.textStyles.footnote2,
                                color = tint,
                                fontWeight = if (item.active) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }
                    repeat(4 - rowItems.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowserCircleButton(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = colors.onSurface, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun BrowserNavSlot(
    icon: ImageVector,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (enabled) colors.onSurface else colors.onSurfaceVariantSummary.copy(alpha = 0.32f),
            modifier = Modifier.size(21.dp),
        )
    }
}
