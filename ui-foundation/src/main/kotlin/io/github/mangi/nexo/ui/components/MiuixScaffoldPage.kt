package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoBackdrop
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Dp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoDesignTokens
import io.github.zhh_lgtm.nexo.ui.foundation.WidePageContent
import io.github.zhh_lgtm.nexo.ui.foundation.horizontalCutoutPadding
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import androidx.compose.ui.unit.dp

/**
 * Nexo 二级列表页的统一骨架：手机折叠大标题、宽屏固定小标题、顶栏毛玻璃、横屏安全区、
 * 宽屏内容居中、滚动边界触感与越界回弹均由此处统一提供。
 */
@Composable
fun NexoListPage(
    title: String,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
    overlay: @Composable () -> Unit = {},
    listState: LazyListState = rememberLazyListState(),
    compactTitle: Boolean = false,
    staticTopBarBackdrop: Boolean = false,
    aboveContent: @Composable () -> Unit = {},
    listBackground: @Composable (sidePadding: Dp) -> Unit = {},
    navigationIcon: @Composable () -> Unit,
    content: LazyListScope.() -> Unit,
) {
    val scrollBehavior = MiuixScrollBehavior()
    val glass = LocalNexoDesignTokens.current.skin.isGlass
    val backdrop = rememberTopBarBackdrop(skipCapture = staticTopBarBackdrop)
    // Keep the same capture layer while crossing the top scroll boundary.
    val activeGlassBackdrop = backdrop
    val topBarColor = topBarContainerColor(activeGlassBackdrop)
    val scrolledProvider = remember(listState) { { listState.canScrollBackward } }
    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = if (glass) androidx.compose.ui.graphics.Color.Transparent else MiuixTheme.colorScheme.background,
        popupHost = {
            CompositionLocalProvider(LocalNexoBackdrop provides (LocalNexoRootBackdrop.current ?: activeGlassBackdrop)) {
                top.yukonga.miuix.kmp.utils.MiuixPopupUtils.Companion.MiuixPopupHost()
            }
        },
        topBar = {
            TopBarBackdrop(activeGlassBackdrop, scrolledProvider = scrolledProvider) {
                Column(Modifier.fillMaxWidth()) {
                    // 顶栏结构仅由页面内容决定，不随皮肤切换跳变。
                    if (compactTitle) {
                        SmallTopAppBar(
                            title = title,
                            color = topBarColor,
                            navigationIcon = navigationIcon,
                            actions = actions,
                            scrollBehavior = scrollBehavior,
                        )
                    } else {
                        AdaptiveTopAppBar(
                            title = title,
                            color = topBarColor,
                            navigationIcon = navigationIcon,
                            actions = actions,
                            scrollBehavior = scrollBehavior,
                        )
                    }
                    Box(Modifier.fillMaxWidth().horizontalCutoutPadding()) {
                        aboveContent()
                    }
                }
            }
        },
    ) { innerPadding ->
        // The atmosphere and the scrolling body share one capture.
        Box(
            Modifier
                .fillMaxSize()
                .captureForTopBar(activeGlassBackdrop)
                .nexoPageAtmosphere(),
        ) {
            WidePageContent(modifier = Modifier.fillMaxSize()) { sidePadding ->
                // LazyColumn reads top padding in measurement, outside of composition.
                val padding = remember(innerPadding, sidePadding) {
                    object : PaddingValues by PaddingValues(horizontal = sidePadding) {
                        override fun calculateTopPadding(): Dp = innerPadding.calculateTopPadding() + 4.dp
                    }
                }
                Box(Modifier.fillMaxSize().horizontalCutoutPadding().overScrollVertical()) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .scrollEndHaptic()
                            .nestedScroll(scrollBehavior.nestedScrollConnection),
                        contentPadding = padding,
                    ) {
                        content()
                        item(key = "bottom_spacer", contentType = "bottom_spacer") {
                            MiuixPageBottomSpacer()
                        }
                    }
                    Box(Modifier.matchParentSize().zIndex(-1f)) { listBackground(sidePadding) }
                }
            }
        }
        CompositionLocalProvider(LocalNexoBackdrop provides (LocalNexoRootBackdrop.current ?: activeGlassBackdrop)) {
            overlay()
        }
    }
}

@Composable
fun MiuixPageBottomSpacer(modifier: Modifier = Modifier) {
    Spacer(
        modifier = modifier
            .height(24.dp)
            .navigationBarsPadding(),
    )
}

/**
 * 自定义内容二级页的低层骨架。调用方负责把顶部 padding、横向安全区与 nested scroll
 * 接入自己的内容；[sidePadding] 用于在宽屏限制实际内容宽度，滚动容器本身仍应保持全宽。
 */
@Composable
fun NexoContentScaffold(
    title: String,
    navigationIcon: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
    compactTitle: Boolean = false,
    content: @Composable (
        paddingValues: PaddingValues,
        scrollBehavior: ScrollBehavior,
        sidePadding: Dp,
    ) -> Unit,
) {
    val scrollBehavior = MiuixScrollBehavior()
    val glass = LocalNexoDesignTokens.current.skin.isGlass
    val backdrop = rememberTopBarBackdrop()
    val topBarColor = topBarContainerColor(backdrop)

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = if (glass) androidx.compose.ui.graphics.Color.Transparent else MiuixTheme.colorScheme.background,
        popupHost = {
            CompositionLocalProvider(LocalNexoBackdrop provides (LocalNexoRootBackdrop.current ?: backdrop)) {
                top.yukonga.miuix.kmp.utils.MiuixPopupUtils.Companion.MiuixPopupHost()
            }
        },
        topBar = {
            TopBarBackdrop(backdrop) {
                if (compactTitle) {
                    SmallTopAppBar(
                        title = title,
                        color = topBarColor,
                        navigationIcon = navigationIcon,
                        actions = actions,
                        scrollBehavior = scrollBehavior,
                    )
                } else {
                    AdaptiveTopAppBar(
                        title = title,
                        color = topBarColor,
                        navigationIcon = navigationIcon,
                        actions = actions,
                        scrollBehavior = scrollBehavior,
                    )
                }
            }
        },
    ) { paddingValues ->
        Box(
            Modifier
                .fillMaxSize()
                .captureForTopBar(backdrop)
                .nexoPageAtmosphere(),
        ) {
            // content 位于 captureForTopBar(backdrop) 内部，绝不能将自身宿主 backdrop
            // 通过 LocalNexoBackdrop 暴露给子组件自采样；局部叠加层需使用独立底层 backdrop。
            CompositionLocalProvider(LocalNexoBackdrop provides null) {
                WidePageContent { sidePadding ->
                    content(paddingValues, scrollBehavior, sidePadding)
                }
            }
        }
    }
}
