package io.github.mangi.nexo.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.data.model.AppearanceGlassStyle
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.app.LocalBlurEnabled
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.MiuixPopupUtils.Companion.MiuixPopupHost
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.blur.layerBackdrop

/** 当前树下方是否具备同窗口 MiuixPopupHost（供二/三级弹窗与下拉菜单自动升级为同窗光学浮层）。 */
internal val LocalNexoOverlayHostAvailable = compositionLocalOf { false }

/**
 * Only readers need to recompose when the first/last overlay toggles capture. A static local
 * invalidates the whole conversation tree at both ends of opening an attachment popup.
 */
internal val LocalNexoRootBackdrop = compositionLocalOf<LayerBackdrop?> { null }

/** 标记是否处于独立 OS Dialog 窗口内部，避免子弹窗错误注册到底层 Activity 的 RootStates。 */
internal val LocalNexoInDialogWindow = compositionLocalOf { false }

/**
 * 按需激活的浮层追踪器：
 * 只有当屏幕上存在激活的 Dialog / BottomSheet / ListPopup 时才挂载整屏 `layerBackdrop`，
 * 闲置滑动和日常打字时保持 0 整屏重录开销，确保 120Hz 流畅度。
 */
internal class NexoOverlayHostTracker {
    var activeCount by mutableIntStateOf(0)
        private set

    fun retain() {
        activeCount++
    }

    fun release() {
        activeCount = (activeCount - 1).coerceAtLeast(0)
    }
}

internal val LocalNexoOverlayTracker = staticCompositionLocalOf<NexoOverlayHostTracker?> { null }

@Composable
internal fun TrackNexoActiveOverlay(active: Boolean) {
    val tracker = LocalNexoOverlayTracker.current
    DisposableEffect(tracker, active) {
        if (tracker != null && active) {
            tracker.retain()
            onDispose { tracker.release() }
        } else {
            onDispose {}
        }
    }
}

/**
 * 统一浮层玻璃窗口宿主：
 * 用透明 Miuix `Scaffold` 建立窗口级 `MiuixPopupHost` 并按需捕获整页内容为 `rootBackdrop`，
 * 让全软件的二级/三级/多级嵌套 Dialog、BottomSheet、Dropdown、ListPopup 在同一绘制层内拥有严格 Z-order 与真实模糊折射。
 */
@Composable
internal fun NexoGlassWindowHost(
    modifier: Modifier = Modifier,
    inDialogWindow: Boolean = false,
    content: @Composable () -> Unit,
) {
    val glass = LocalNexoDesignTokens.current.skin.isGlass
    val policy = rememberGlassRenderPolicy()
    val shouldSample = if (glass) {
        policy.sampleBackdrop
    } else {
        LocalBlurEnabled.current && isRuntimeShaderSupported() && LocalView.current.isHardwareAccelerated
    }
    val tracker = remember { NexoOverlayHostTracker() }
    val hostBackdrop = if (shouldSample) rememberLayerBackdrop() else null
    val recordHostBackdrop = shouldSample && hostBackdrop != null && tracker.activeCount > 0
    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        popupHost = {
            CompositionLocalProvider(
                LocalNexoOverlayHostAvailable provides true,
                LocalNexoInDialogWindow provides inDialogWindow,
                LocalNexoOverlayTracker provides tracker,
                LocalNexoRootBackdrop provides hostBackdrop.takeIf { recordHostBackdrop },
                LocalNexoBackdrop provides hostBackdrop.takeIf { recordHostBackdrop },
            ) {
                MiuixPopupHost()
            }
        },
    ) { _ ->
        CompositionLocalProvider(
            LocalNexoOverlayHostAvailable provides true,
            LocalNexoInDialogWindow provides inDialogWindow,
            LocalNexoOverlayTracker provides tracker,
            // 主内容树本身位于 Modifier.layerBackdrop(hostBackdrop) 内部，绝不能在主内容树内采样 hostBackdrop（否则会导致 RenderNode 递归自绘闪退）；
            // 仅在同级隔离的 popupHost 树内暴露 LocalNexoRootBackdrop。
            LocalNexoRootBackdrop provides null,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (recordHostBackdrop) Modifier.layerBackdrop(hostBackdrop) else Modifier)
                    .then(if (recordHostBackdrop && !inDialogWindow && glass) Modifier.nexoPageAtmosphere() else Modifier),
            ) {
                content()
            }
        }
    }
}

/**
 * 全软件统一的 iOS 27 流体分段控制器：
 * 等宽模式使用弹簧滑动的高光液态滑块（Liquid Pill Indicator），超长多标签平滑降级为横向滚动胶囊。
 * 替代历史并存的 NexoSettingsTabs 与 NexoSegmentedTabs，彻底消除视觉分叉。
 */
@Composable
internal fun NexoFluidSegmentedTabs(
    tabs: List<String>,
    selectedTabIndex: Int,
    onTabSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (tabs.isEmpty()) return
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoDesignTokens.current
    val glass = tokens.skin.isGlass
    val clear = glass && tokens.glassStyle == AppearanceGlassStyle.CLEAR
    val theme = LocalNexoThemeTokens.current
    val dark = theme.isDark
    val canvasUnderlay = if (LocalNexoSettingsVisuals.current) theme.canvasUnderlay else Color.Transparent
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val labelStyle = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.SemiBold)
    val requiredItemWidth = remember(tabs, labelStyle, density, textMeasurer) {
        val widestLabel = tabs.maxOf { textMeasurer.measure(it, labelStyle, maxLines = 1).size.width }
        with(density) { widestLabel.toDp() } + 28.dp
    }
    val outerRadius = (if (glass) 18.dp else 10.dp).scaledNexoCorner(tokens.cornerRadiusScale)
    val pillRadius = (if (glass) 14.dp else 8.dp).scaledNexoCorner(tokens.cornerRadiusScale)
    val outerShape = remember(outerRadius) { smoothShape(outerRadius) }
    val pillShape = remember(pillRadius) { smoothShape(pillRadius) }
    val trackFill = when {
        !glass -> if (dark) Color(0x1AFFFFFF) else Color(0x0F000000)
        dark -> Color.Black.copy(alpha = if (clear) 0.30f else 0.38f)
        else -> Color(0xFF0F172A).copy(alpha = if (clear) 0.055f else 0.050f)
    }
    val trackBorder = when {
        !glass -> Color.Transparent
        tokens.borderIntensity <= 0.02f -> Color.Transparent
        dark -> Color.White.copy(alpha = (0.11f * tokens.borderIntensity).coerceIn(0f, 0.5f))
        else -> Color(0xFF0F172A).copy(alpha = (0.055f * tokens.borderIntensity).coerceIn(0f, 0.35f))
    }
    val pillFill = when {
        !glass -> if (dark) Color(0xFF2C2E33) else Color.White
        dark -> Color.White.copy(alpha = if (clear) 0.16f else 0.20f)
        else -> Color.White.copy(alpha = if (clear) 0.82f else 0.92f)
    }
    val pillBorder = when {
        !glass -> if (dark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.04f)
        dark -> Color.White.copy(alpha = 0.24f)
        else -> Color.White.copy(alpha = 0.90f)
    }
    val trackPadding = if (glass) 4.dp else 3.dp
    val tabHeight = if (glass) 38.dp else 36.dp

    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        BoxWithConstraints(
            modifier = Modifier
                .widthIn(max = 920.dp)
                .fillMaxWidth()
                .clip(outerShape)
                .background(trackFill.compositeOver(canvasUnderlay), outerShape)
                .then(
                    if (trackBorder != Color.Transparent) {
                        Modifier.border(width = 0.65.dp, color = trackBorder, shape = outerShape)
                    } else {
                        Modifier
                    },
                )
                .padding(trackPadding),
        ) {
            val spacing = if (glass) 4.dp else 3.dp
            val equalWidth = (maxWidth - spacing * (tabs.size - 1)) / tabs.size
            if (tabs.size <= 4 && requiredItemWidth <= equalWidth) {
                val safeIndex = selectedTabIndex.coerceIn(0, tabs.lastIndex)
                val clearTabs = glass && LocalNexoDesignTokens.current.glassStyle == AppearanceGlassStyle.CLEAR
                val tabDensity = LocalDensity.current
                val equalWidthPx = with(tabDensity) { equalWidth.toPx().coerceAtLeast(1f) }
                val targetOffset = (equalWidth + spacing) * safeIndex
                val targetOffsetPx = with(tabDensity) { targetOffset.toPx() }
                val indicatorOffsetState = animateDpAsState(
                    targetValue = targetOffset,
                    animationSpec = if (clearTabs) NexoMotion.liquidSpring() else NexoMotion.frostedSpring(),
                    label = "fluid-tab-offset",
                )
                Box(modifier = Modifier.fillMaxWidth()) {
                    // 滑动高光胶囊底座：Glasmio 采用晶透白琉璃胶囊，COUI 采用纯白无边框微阴影滑块
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(indicatorOffsetState.value.roundToPx(), 0) }
                            .graphicsLayer {
                                val deltaRatio = (kotlin.math.abs(targetOffsetPx - indicatorOffsetState.value.toPx()) / equalWidthPx).coerceIn(0f, 1f)
                                scaleX = if (clearTabs) 1f + deltaRatio * 0.085f else 1f + deltaRatio * 0.045f
                                scaleY = if (clearTabs) 1f - deltaRatio * 0.032f else 1f - deltaRatio * 0.018f
                            }
                            .width(equalWidth)
                            .height(tabHeight)
                            .shadow(
                                elevation = if (glass) 1.5.dp else 1.dp,
                                shape = pillShape,
                                clip = false,
                                ambientColor = Color.Black.copy(alpha = if (dark) 0.22f else 0.06f),
                                spotColor = Color.Black.copy(alpha = if (dark) 0.28f else 0.08f),
                            )
                            .clip(pillShape)
                            .background(pillFill, pillShape)
                            .border(width = 0.5.dp, color = pillBorder, shape = pillShape),
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(spacing),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        tabs.forEachIndexed { index, title ->
                            FluidTabLabel(
                                text = title,
                                selected = index == safeIndex,
                                onClick = { if (index != selectedTabIndex) onTabSelected(index) },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(tabHeight),
                            )
                        }
                    }
                }
            } else {
                val state = rememberLazyListState(initialFirstVisibleItemIndex = selectedTabIndex.coerceAtLeast(0))
                LaunchedEffect(selectedTabIndex, tabs.size) {
                    if (selectedTabIndex in tabs.indices) state.animateScrollToItem(selectedTabIndex)
                }
                LazyRow(
                    state = state,
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(spacing),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    itemsIndexed(tabs, key = { index, _ -> index }) { index, title ->
                        val selected = index == selectedTabIndex
                        Box(
                            modifier = Modifier
                                .width(requiredItemWidth.coerceIn(88.dp, 240.dp))
                                .height(tabHeight)
                                .then(
                                    if (selected) {
                                        Modifier
                                            .shadow(
                                                elevation = 1.dp,
                                                shape = pillShape,
                                                clip = false,
                                                ambientColor = Color.Black.copy(alpha = if (dark) 0.20f else 0.05f),
                                                spotColor = Color.Black.copy(alpha = if (dark) 0.24f else 0.07f),
                                            )
                                            .clip(pillShape)
                                            .background(pillFill, pillShape)
                                            .border(0.5.dp, pillBorder, pillShape)
                                    } else {
                                        Modifier.clip(pillShape)
                                    },
                                ),
                        ) {
                            FluidTabLabel(
                                text = title,
                                selected = selected,
                                onClick = { if (index != selectedTabIndex) onTabSelected(index) },
                                modifier = Modifier.fillMaxWidth().height(tabHeight),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FluidTabLabel(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val textColor by animateColorAsState(
        targetValue = if (selected) colors.onSurface else colors.onSurfaceVariantSummary,
        animationSpec = tween(durationMillis = 150),
        label = "fluid-tab-color",
    )
    Box(
        modifier = modifier
            .nexoPressScale(interactionSource, enabled = true, pressedScale = 0.95f, label = "tab:$text")
            .clip(remember { smoothShape(10.dp) })
            .clickable(
                interactionSource = interactionSource,
                indication = nexoRippleIndication(),
                role = Role.Tab,
                onClick = onClick,
            )
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.body2.copy(
                fontSize = 13.sp,
                lineHeight = 18.sp,
            ),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * 统一悬浮弹出容器（用于气泡菜单、选择器、快捷列表）：
 * 自动适配 iOS 27 全透晶玻与柔雾毛玻璃光学边界，统一 20dp 连续曲率与立体投影。
 */
@Composable
internal fun NexoGlassPopupSurface(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 20.dp,
    shadowElevation: Dp? = null,
    contentPadding: PaddingValues = PaddingValues(6.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val tokens = LocalNexoDesignTokens.current
    val appearance = LocalAppearanceSettings.current
    val glass = tokens.skin.isGlass
    val backdrop = LocalNexoBackdrop.current ?: LocalNexoRootBackdrop.current
    val dialogCornerRatio = (appearance.dialogCornerRadiusDp.coerceIn(14f, 38f) / 26f)
    val scaledRadius = (cornerRadius.value * dialogCornerRatio).dp.scaledNexoCorner(tokens.cornerRadiusScale)
    val shape = remember(scaledRadius) { smoothShape(scaledRadius) }
    val shadowMul = appearance.shadowIntensity.coerceIn(0f, 1.8f)
    val resolvedShadow = if (!tokens.surfaceShadowEnabled || shadowMul <= 0.02f) {
        0.dp
    } else {
        ((shadowElevation ?: if (glass) 10.dp else 8.dp).value * shadowMul).dp
    }
    val dialogOp = appearance.dialogOpacityMultiplier.coerceIn(0.25f, 1.45f)
    val dialogBorderMul = appearance.dialogBorderIntensity.coerceIn(0f, 1.8f)
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.42f
    Box(
        modifier = modifier
            .then(
                if (resolvedShadow > 0.dp) {
                    Modifier.shadow(
                        elevation = resolvedShadow,
                        shape = shape,
                        clip = false,
                        ambientColor = Color.Black.copy(alpha = 0.12f),
                        spotColor = Color.Black.copy(alpha = 0.16f),
                    )
                } else {
                    Modifier
                },
            )
            .clip(shape),
    ) {
        if (glass && backdrop != null) {
            NexoGlassBackdrop(
                modifier = Modifier.matchParentSize(),
                backdrop = backdrop,
                cornerRadius = scaledRadius,
                selected = true,
                refract = true,
                intensity = (0.92f * dialogOp).coerceIn(0.18f, 1.45f),
                scaleCorner = false,
            )
        } else if (glass) {
            val fallbackFill = if (dark) Color(0xFF151A28) else Color(0xFFF8FAFF)
            val fallbackAlpha = (0.82f * dialogOp).coerceIn(0.22f, 0.98f)
            val rimColor = if (dark) Color.White.copy(alpha = (0.20f * dialogBorderMul).coerceIn(0f, 0.55f))
            else Color.White.copy(alpha = (0.82f * dialogBorderMul).coerceIn(0f, 0.95f))
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(fallbackFill.copy(alpha = fallbackAlpha), shape)
                    .then(if (dialogBorderMul > 0.02f) Modifier.border(0.75.dp, rimColor, shape) else Modifier),
            )
        } else {
            val classicFill = if (dark) Color(0xFF1E2028) else Color.White
            val classicAlpha = if (dialogOp >= 0.99f) 1f else dialogOp.coerceIn(0.25f, 1f)
            val rimColor = if (dark) Color.White.copy(alpha = (0.12f * dialogBorderMul).coerceIn(0f, 0.45f))
            else Color(0xFF0F172A).copy(alpha = (0.08f * dialogBorderMul).coerceIn(0f, 0.32f))
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(classicFill.copy(alpha = classicAlpha), shape)
                    .then(if (dialogBorderMul > 0.02f) Modifier.border(0.65.dp, rimColor, shape) else Modifier),
            )
        }
        Column(
            modifier = Modifier.padding(contentPadding),
            content = content,
        )
    }
}

/**
 * 统一底部滑出面板表面（BottomSheet / 预览抽屉 / 结果卡）：
 * 顶部连续曲率 + 标准化胶囊抓手条（Grabber）+ 低开销光学玻璃层。
 */
@Composable
internal fun NexoGlassSheetSurface(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 28.dp,
    showGrabber: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoDesignTokens.current
    val appearance = LocalAppearanceSettings.current
    val dark = colors.surface.luminance() < 0.42f
    val glass = tokens.skin.isGlass
    val backdrop = LocalNexoRootBackdrop.current ?: LocalNexoBackdrop.current
    val baseCorner = if (cornerRadius == 28.dp) appearance.dialogCornerRadiusDp.coerceIn(14f, 38f).dp else cornerRadius
    val scaledRadius = baseCorner.scaledNexoCorner(tokens.cornerRadiusScale)
    val shape = remember(scaledRadius) {
        NexoSmoothShape(
            topStart = scaledRadius,
            topEnd = scaledRadius,
            bottomStart = scaledRadius,
            bottomEnd = scaledRadius,
        )
    }
    val dialogOp = appearance.dialogOpacityMultiplier.coerceIn(0.25f, 1.45f)
    val dialogBorderMul = appearance.dialogBorderIntensity.coerceIn(0f, 1.8f)
    Box(
        modifier = modifier
            .then(
                if (tokens.surfaceShadowEnabled) {
                    Modifier.shadow(
                        elevation = if (glass) 12.dp else 8.dp,
                        shape = shape,
                        clip = false,
                        ambientColor = Color.Black.copy(alpha = if (dark) 0.34f else 0.10f),
                        spotColor = Color.Black.copy(alpha = if (dark) 0.40f else 0.14f),
                    )
                } else {
                    Modifier
                },
            )
            .clip(shape),
    ) {
        if (glass && backdrop != null) {
            NexoGlassBackdrop(
                modifier = Modifier.matchParentSize(),
                backdrop = backdrop,
                cornerRadius = scaledRadius,
                selected = true,
                refract = true,
                intensity = (0.94f * dialogOp).coerceIn(0.18f, 1.45f),
                scaleCorner = false,
            )
        } else if (glass) {
            val fallbackFill = if (dark) Color(0xFF151A28) else Color(0xFFF8FAFF)
            val fallbackAlpha = (0.84f * dialogOp).coerceIn(0.22f, 0.98f)
            val rimColor = if (dark) Color.White.copy(alpha = (0.20f * dialogBorderMul).coerceIn(0f, 0.55f))
            else Color.White.copy(alpha = (0.82f * dialogBorderMul).coerceIn(0f, 0.95f))
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(fallbackFill.copy(alpha = fallbackAlpha), shape)
                    .then(if (dialogBorderMul > 0.02f) Modifier.border(0.75.dp, rimColor, shape) else Modifier),
            )
        } else {
            val classicFill = if (dark) Color(0xFF1E2028) else Color.White
            val classicAlpha = if (dialogOp >= 0.99f) 1f else dialogOp.coerceIn(0.25f, 1f)
            val rimColor = if (dark) Color.White.copy(alpha = (0.12f * dialogBorderMul).coerceIn(0f, 0.45f))
            else Color(0xFF0F172A).copy(alpha = (0.08f * dialogBorderMul).coerceIn(0f, 0.32f))
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(classicFill.copy(alpha = classicAlpha), shape)
                    .then(if (dialogBorderMul > 0.02f) Modifier.border(0.65.dp, rimColor, shape) else Modifier),
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(contentPadding),
        ) {
            if (showGrabber) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(bottom = 12.dp)
                        .width(36.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(
                            colors.onSurface.copy(alpha = if (dark) 0.24f else 0.18f),
                        ),
                )
            }
            content()
        }
    }
}

/**
 * 统一模态对话框宿主：
 * 收口全软件对话框背景颜色、标题/正文排版与圆角规范。
 */
@Composable
internal fun NexoGlassDialog(
    show: Boolean,
    title: String,
    onDismissRequest: () -> Unit,
    summary: String? = null,
    content: @Composable () -> Unit,
) {
    NexoWindowDialog(
        show = show,
        title = title,
        summary = summary,
        onDismissRequest = onDismissRequest,
        content = content,
    )
}
