package io.github.mangi.nexo.ui.components

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import top.yukonga.miuix.kmp.basic.ScrollBehavior

/**
 * Nexo 二级列表页的统一骨架：手机折叠大标题、宽屏固定小标题、顶栏毛玻璃、横屏安全区、
 * 宽屏内容居中、滚动边界触感与越界回弹均由此处统一提供。
 */
@Composable
fun MiuixScaffoldPage(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
    overlay: @Composable () -> Unit = {},
    listState: LazyListState = rememberLazyListState(),
    compactTitle: Boolean = false,
    staticTopBarBackdrop: Boolean = false,
    aboveContent: @Composable () -> Unit = {},
    listBackground: @Composable (sidePadding: Dp) -> Unit = {},
    content: LazyListScope.() -> Unit,
) {
    NexoListPage(
        title, modifier, actions, overlay, listState, compactTitle, staticTopBarBackdrop,
        aboveContent, listBackground, navigationIcon = { MiuixBackButton(onClick = onBack) },
        content = content,
    )
}

/**
 * 自定义内容二级页的低层骨架。调用方负责把顶部 padding、横向安全区与 nested scroll
 * 接入自己的内容；[sidePadding] 用于在宽屏限制实际内容宽度，滚动容器本身仍应保持全宽。
 */
@Composable
fun MiuixScaffold(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
    compactTitle: Boolean = false,
    content: @Composable (
        paddingValues: PaddingValues,
        scrollBehavior: ScrollBehavior,
        sidePadding: Dp,
    ) -> Unit,
) {
    NexoContentScaffold(
        title = title, navigationIcon = { MiuixBackButton(onClick = onBack) },
        modifier = modifier, actions = actions, compactTitle = compactTitle, content = content,
    )
}
