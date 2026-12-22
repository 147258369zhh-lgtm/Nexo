package io.github.mangi.nexo.ui.components

import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.gestures.AnchoredDraggableDefaults
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import io.github.zhh_lgtm.nexo.ui.foundation.ReportNexoMotionBlock
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.theme.MiuixTheme

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.unit.Dp
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop

private object ConversationPaneMetrics {
    val PaneMaxWidth = 340.dp
    val PaneWidthFraction = 0.84f
    const val ChatScrimAlpha = 0.16f
    const val SettleDampingRatio = 1f
    const val SettleStiffness = 146f
    const val SettleVisibilityThresholdPx = 0.5f
    const val SettlePositionThresholdFraction = 0.5f
}

@Composable
fun ConversationDrawer(
    visible: Boolean,
    backHandlerEnabled: Boolean,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier,
    compactPane: Boolean,
    containerColor: Color,
    glassDrawerEnabled: Boolean,
    closeLabel: String,
    glassSurface: @Composable (LayerBackdrop, Modifier) -> Unit,
    panel: @Composable (LayerBackdrop?, Dp, LazyListState, Boolean, Modifier) -> Unit,
    content: @Composable () -> Unit,
) {
    val sceneLifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.CREATED)
    val navigationEventState = rememberNavigationEventState(NavigationEventInfo.None)

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val paneWidth = if (compactPane) minOf(maxWidth * 0.9f, 304.dp) else
            minOf(maxWidth * ConversationPaneMetrics.PaneWidthFraction, ConversationPaneMetrics.PaneMaxWidth)
        val paneWidthPx = with(density) { paneWidth.toPx() }
        val anchors = remember(paneWidthPx) {
            DraggableAnchors {
                ConversationPaneAnchor.Closed at 0f
                ConversationPaneAnchor.Open at paneWidthPx
            }
        }
        val paneDragState = remember {
            AnchoredDraggableState(
                initialValue = if (visible) ConversationPaneAnchor.Open else ConversationPaneAnchor.Closed,
                anchors = anchors,
            )
        }
        val settleAnimation = remember {
            spring<Float>(
                dampingRatio = ConversationPaneMetrics.SettleDampingRatio,
                stiffness = ConversationPaneMetrics.SettleStiffness,
                visibilityThreshold = ConversationPaneMetrics.SettleVisibilityThresholdPx,
            )
        }
        val flingBehavior = AnchoredDraggableDefaults.flingBehavior(
            state = paneDragState,
            positionalThreshold = { distance ->
                distance * ConversationPaneMetrics.SettlePositionThresholdFraction
            },
            animationSpec = settleAnimation,
        )
        val currentVisible by rememberUpdatedState(visible)
        val currentOnOpen by rememberUpdatedState(onOpen)
        val currentOnDismiss by rememberUpdatedState(onDismiss)
        val hapticFeedback = LocalHapticFeedback.current
        val currentHapticFeedback by rememberUpdatedState(hapticFeedback)
        val dragInteractions = remember { MutableInteractionSource() }
        val isDragging by dragInteractions.collectIsDraggedAsState()
        LaunchedEffect(dragInteractions) {
            dragInteractions.interactions.collect { interaction ->
                if (interaction is DragInteraction.Stop) {
                    currentHapticFeedback.performHapticFeedback(HapticFeedbackType.GestureEnd)
                }
            }
        }
        val isRevealed by remember(paneDragState) {
            derivedStateOf {
                val offset = paneDragState.offset
                !offset.isNaN() && offset > 0.5f
            }
        }
        val fullyOpen by remember(paneDragState, paneWidthPx) {
            derivedStateOf { paneDragState.offset >= paneWidthPx - 0.5f }
        }
        val mounted = visible || isRevealed
        ReportNexoMotionBlock(mounted && (isDragging || !fullyOpen || paneDragState.isAnimationRunning))
        // The list survives closing, while panel subscriptions and sampling layers do not.
        val panelListState = rememberLazyListState()
        val scope = rememberCoroutineScope()
        val focusManager = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        val closePane: () -> Unit = {
            currentHapticFeedback.performHapticFeedback(HapticFeedbackType.GestureEnd)
            focusManager.clearFocus()
            keyboard?.hide()
            if (currentVisible) {
                currentOnDismiss()
            } else {
                scope.launch { paneDragState.animateTo(ConversationPaneAnchor.Closed, settleAnimation) }
            }
        }
        LaunchedEffect(isRevealed) {
            if (isRevealed) {
                focusManager.clearFocus()
                keyboard?.hide()
            }
        }

        SideEffect {
            paneDragState.updateAnchors(anchors)
        }

        LaunchedEffect(visible, paneWidthPx) {
            if (!visible && isRevealed) {
                focusManager.clearFocus()
                keyboard?.hide()
            }
            val target = if (visible) ConversationPaneAnchor.Open else ConversationPaneAnchor.Closed
            if (paneDragState.targetValue != target || paneDragState.settledValue != target) {
                paneDragState.animateTo(target, settleAnimation)
            }
        }

        LaunchedEffect(paneDragState) {
            conversationPaneSettledValues(paneDragState) { isDragging }.collectLatest { settledValue ->
                val settledOpen = settledValue == ConversationPaneAnchor.Open
                if (settledOpen != currentVisible) {
                    if (settledOpen) {
                        currentOnOpen()
                    } else {
                        focusManager.clearFocus()
                        keyboard?.hide()
                        currentOnDismiss()
                    }
                }
            }
        }

        // NavDisplay 的退出条目在转场期间仍会保留组合；仅允许已稳定显示的首页
        // 处理侧栏返回，避免它抢先消费二级页面的第一次返回事件。
        NavigationBackHandler(
            state = navigationEventState,
            isBackEnabled = isRevealed &&
                backHandlerEnabled &&
                sceneLifecycleState == Lifecycle.State.RESUMED,
            onBackCompleted = closePane,
        )

        val drawerBackdrop = if (glassDrawerEnabled && mounted) {
            top.yukonga.miuix.kmp.blur.rememberLayerBackdrop()
        } else null

        Box(
            modifier = Modifier.fillMaxSize()
                .clipToBounds()
                .background(if (glassDrawerEnabled) MiuixTheme.colorScheme.background else containerColor)
                .pointerInput(backHandlerEnabled, visible, paneWidthPx, sceneLifecycleState) {
                    if (visible || !backHandlerEnabled || sceneLifecycleState != Lifecycle.State.RESUMED) {
                        return@pointerInput
                    }
                    val edgeWidthPx = size.width * HomeSwipeGesturePolicy.LEFT_EDGE_END_FRACTION
                    val openThresholdPx = with(density) { 40.dp.toPx() }
                    val flickVelocityPx = with(density) { 360.dp.toPx() }
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (down.position.x > edgeWidthPx) return@awaitEachGesture
                        // 顶部区域专用于会话/会议室切换，统一列表响应下方侧栏区。
                        if (down.position.y < size.height * HomeSwipeGesturePolicy.LOWER_ZONE_START_FRACTION) return@awaitEachGesture
                        val velocityTracker = VelocityTracker()
                        velocityTracker.addPosition(down.uptimeMillis, down.position)
                        val slop = viewConfiguration.touchSlop
                        var opening = false
                        var cancelled = true
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (change.isConsumed) break
                                velocityTracker.addPosition(change.uptimeMillis, change.position)
                                if (!change.pressed) {
                                    cancelled = false
                                    break
                                }
                                if (!opening) {
                                    val totalDx = change.position.x - down.position.x
                                    val totalDy = change.position.y - down.position.y
                                    if (kotlin.math.abs(totalDy) > slop && kotlin.math.abs(totalDy) >= kotlin.math.abs(totalDx)) {
                                        return@awaitEachGesture
                                    }
                                    if (totalDx > slop && totalDx > kotlin.math.abs(totalDy) * 1.4f) {
                                        opening = true
                                        paneDragState.dispatchRawDelta(totalDx)
                                        change.consume()
                                    }
                                } else {
                                    val delta = change.positionChange().x
                                    if (delta != 0f) {
                                        paneDragState.dispatchRawDelta(delta)
                                    }
                                    change.consume()
                                }
                            }
                        } finally {
                            if (opening) {
                                val velocityX = velocityTracker.calculateVelocity().x
                                val shouldOpen = !cancelled && (
                                    velocityX >= flickVelocityPx ||
                                        (velocityX > -flickVelocityPx && paneDragState.offset >= openThresholdPx)
                                    )
                                if (shouldOpen) {
                                    currentHapticFeedback.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                    currentOnOpen()
                                } else if (!currentVisible) {
                                    scope.launch {
                                        paneDragState.animateTo(
                                            ConversationPaneAnchor.Closed,
                                            settleAnimation,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                // 关闭时不让整页拖拽抢占首页的中央切换与右侧详情手势；左边缘右滑和菜单
                // 可打开侧栏，打开后仍可在内容区向左拖动关闭。
                .anchoredDraggable(
                    state = paneDragState,
                    reverseDirection = false,
                    orientation = Orientation.Horizontal,
                    enabled = backHandlerEnabled && isRevealed && sceneLifecycleState == Lifecycle.State.RESUMED,
                    flingBehavior = flingBehavior,
                    interactionSource = dragInteractions,
                ),
            contentAlignment = AbsoluteAlignment.TopLeft,
        ) {
            Layout(
                modifier = Modifier.fillMaxSize(),
                content = {
                    if (mounted) {
                        val drawerDark = MiuixTheme.colorScheme.surface.luminance() < 0.42f
                        Box(modifier = Modifier.width(paneWidth).fillMaxHeight()) {
                            if (glassDrawerEnabled && drawerBackdrop != null) {
                                glassSurface(drawerBackdrop, Modifier.matchParentSize())
                            }
                            panel(
                                drawerBackdrop, paneWidth, panelListState, isRevealed,
                                Modifier.focusProperties { onEnter = { if (!isRevealed) cancelFocusChange() } }
                                    .focusGroup()
                                    .then(if (!isRevealed) Modifier.clearAndSetSemantics {} else Modifier),
                            )
                            if (glassDrawerEnabled && drawerBackdrop != null) {
                                Box(
                                    Modifier
                                        .align(Alignment.CenterEnd)
                                        .width(0.75.dp)
                                        .fillMaxHeight()
                                        .background(if (drawerDark) Color.White.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.72f)),
                                )
                            }
                        }
                    } else {
                        Box(Modifier.fillMaxSize())
                    }
                    Box(
                        modifier = Modifier.fillMaxSize()
                            .then(
                                if (glassDrawerEnabled && drawerBackdrop != null) {
                                    Modifier.layerBackdrop(drawerBackdrop)
                                } else Modifier,
                            )
                            .background(MiuixTheme.colorScheme.background),
                    ) {
                        Box(
                            modifier = Modifier
                                .focusProperties {
                                    onEnter = { if (isRevealed) cancelFocusChange() }
                                }
                                .focusGroup()
                                .then(if (isRevealed) Modifier.clearAndSetSemantics {} else Modifier),
                        ) {
                            content()
                        }
                    }
                    // 独立压暗与点按关闭遮罩层：位于主舞台之上、侧栏之下，不污染 backdrop 采集层，
                    // 避免动画每帧更新压暗透明度时触发整屏重录与模糊闪烁。
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black)
                            .then(
                                if (isRevealed) {
                                    Modifier.clickable(
                                        interactionSource = null,
                                        indication = null,
                                        onClickLabel = closeLabel,
                                        onClick = closePane,
                                    )
                                } else {
                                    Modifier
                                },
                            ),
                    )
                },
            ) { measurables, constraints ->
                val panel = measurables[0].measure(Constraints.fixed(paneWidthPx.roundToInt(), constraints.maxHeight))
                val page = measurables[1].measure(Constraints.fixed(constraints.maxWidth, constraints.maxHeight))
                val scrim = measurables[2].measure(Constraints.fixed(constraints.maxWidth, constraints.maxHeight))
                layout(constraints.maxWidth, constraints.maxHeight) {
                    // Read the offset inside layer blocks so gestures don't re-place the page.
                    panel.placeWithLayer(0, 0, zIndex = if (glassDrawerEnabled) 1f else 0f) {
                        translationX = conversationPaneMotion(paneDragState.offset, paneWidthPx).foregroundOffset - panel.width
                    }
                    if (glassDrawerEnabled) {
                        page.place(0, 0, zIndex = 0f)
                    } else {
                        page.placeWithLayer(0, 0, zIndex = 0.5f) {
                            translationX = conversationPaneMotion(paneDragState.offset, paneWidthPx).foregroundOffset
                        }
                    }
                    scrim.placeWithLayer(0, 0, zIndex = 0.75f) {
                        val motion = conversationPaneMotion(paneDragState.offset, paneWidthPx)
                        translationX = if (glassDrawerEnabled) 0f else motion.foregroundOffset
                        // A single solid rectangle needs no full-screen offscreen alpha buffer.
                        compositingStrategy = CompositingStrategy.ModulateAlpha
                        alpha = if (motion.progress > 0.001f) ConversationPaneMetrics.ChatScrimAlpha * motion.progress else 0f
                    }
                }
            }
        }
    }
}
